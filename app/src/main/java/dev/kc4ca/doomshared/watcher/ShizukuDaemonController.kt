package dev.kc4ca.doomshared.watcher

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import dev.kc4ca.doomshared.BuildConfig
import dev.kc4ca.doomshared.mode.CaptureMode
import dev.kc4ca.doomshared.settings.Prefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages the notification-free Shizuku daemon (`daemon(true)` UserService).
 *
 * Requires NO Foreground Service and posts NO ongoing notification: the
 * watcher runs inside Shizuku's independent process (`shizuku_daemon`) and
 * wakes Doomshared via [WatcherEventReceiver] only when a share resolves.
 */
object ShizukuDaemonController {

    private const val TAG = "Doomshared.ShizukuDmn"

    data class DaemonState(
        val connected: Boolean = false,
        val daemonRunning: Boolean = false,
        val privilegedUid: Int = -1,
        val detail: String? = null,
    )

    private val _state = MutableStateFlow(DaemonState())
    val state: StateFlow<DaemonState> = _state.asStateFlow()

    private val active = AtomicBoolean(false)
    @Volatile private var bound = false
    @Volatile private var remote: IPrivilegedShellService? = null
    @Volatile private var appContext: Context? = null

    private fun buildArgs(ctx: Context): Shizuku.UserServiceArgs =
        Shizuku.UserServiceArgs(
            ComponentName(ctx.packageName, ShizukuShellUserService::class.java.name),
        )
            .daemon(true)
            .processNameSuffix("shizuku_daemon")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val ctx = appContext ?: return
            if (!active.get()) {
                // Stopped while bind was in flight — tear down cleanly.
                runCatching {
                    binder?.let { IPrivilegedShellService.Stub.asInterface(it).destroy() }
                }
                return
            }
            if (binder == null || !binder.pingBinder()) {
                _state.value = DaemonState(detail = "invalid_binder")
                return
            }
            val svc = IPrivilegedShellService.Stub.asInterface(binder)
            remote = svc
            val uid = runCatching { svc.uid }.getOrDefault(-1)
            val token = Prefs.get(ctx).watcherToken
            runCatching {
                if (!svc.isDaemonRunning) {
                    svc.startDaemonWatcher(ctx.packageName, token)
                }
                val running = svc.isDaemonRunning
                Log.i(TAG, "[SHIZUKU] daemon connected (uid=$uid running=$running)")
                _state.value = DaemonState(
                    connected = running,
                    daemonRunning = running,
                    privilegedUid = uid,
                    detail = if (running) "daemon_active" else "daemon_not_running",
                )
            }.onFailure {
                Log.w(TAG, "[SHIZUKU] daemon start failed: ${it.message}")
                _state.value = DaemonState(detail = it.message)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "[SHIZUKU] daemon disconnected")
            remote = null
            bound = false
            if (active.get()) {
                _state.value = DaemonState(detail = "disconnected")
            }
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        if (active.get()) appContext?.let { tryBind(it) }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        remote = null
        bound = false
        if (active.get()) _state.value = DaemonState(detail = "shizuku_dead")
    }

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { _, result ->
        if (active.get() && result == PackageManager.PERMISSION_GRANTED) {
            appContext?.let { tryBind(it) }
        }
    }

    /** Ensure the notification-free Shizuku daemon is started and bound. */
    fun ensureStarted(context: Context) {
        val ctx = context.applicationContext
        val prefs = Prefs.get(ctx)
        if (prefs.captureMode != CaptureMode.SHIZUKU || !prefs.shizukuDaemonMode) {
            stop(ctx)
            return
        }
        appContext = ctx

        val svc = remote
        if (active.get() && svc != null && runCatching { svc.asBinder().pingBinder() }.getOrDefault(false)) {
            val running = runCatching { svc.isDaemonRunning }.getOrDefault(false)
            if (running) {
                val uid = runCatching { svc.uid }.getOrDefault(_state.value.privilegedUid)
                _state.value = DaemonState(
                    connected = true,
                    daemonRunning = true,
                    privilegedUid = uid,
                    detail = "daemon_active",
                )
                return
            }
        }

        if (active.compareAndSet(false, true)) {
            runCatching {
                Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
                Shizuku.addBinderDeadListener(binderDeadListener)
                Shizuku.addRequestPermissionResultListener(permissionListener)
            }
        }
        tryBind(ctx)
    }

    private fun tryBind(ctx: Context) {
        if (!active.get()) return
        if (bound && remote != null) return
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            _state.value = DaemonState(detail = "shizuku_not_running")
            return
        }
        if (runCatching { Shizuku.isPreV11() }.getOrDefault(true)) {
            _state.value = DaemonState(detail = "shizuku_too_old")
            return
        }
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!granted) {
            _state.value = DaemonState(detail = "permission_required")
            return
        }

        _state.value = DaemonState(detail = "connecting")
        runCatching {
            bound = true
            Shizuku.bindUserService(buildArgs(ctx), connection)
        }.onFailure {
            bound = false
            Log.w(TAG, "[SHIZUKU] daemon bind failed: ${it.message}")
            _state.value = DaemonState(detail = it.message)
        }
    }

    /** Explicitly tear down and kill the Shizuku daemon process (zero leaks). */
    fun stop(context: Context) {
        val ctx = context.applicationContext
        active.set(false)
        runCatching { Shizuku.removeBinderReceivedListener(binderReceivedListener) }
        runCatching { Shizuku.removeBinderDeadListener(binderDeadListener) }
        runCatching { Shizuku.removeRequestPermissionResultListener(permissionListener) }
        runCatching { remote?.stopDaemonWatcher() }
        runCatching { remote?.destroy() }
        if (bound || runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            runCatching { Shizuku.unbindUserService(buildArgs(ctx), connection, true) }
        }
        remote = null
        bound = false
        _state.value = DaemonState()
    }

    fun grantManageMedia(packageName: String): Boolean = runCatching {
        remote?.grantManageMedia(packageName) == true
    }.getOrDefault(false)
}
