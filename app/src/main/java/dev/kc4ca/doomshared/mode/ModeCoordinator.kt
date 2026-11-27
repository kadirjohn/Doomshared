package dev.kc4ca.doomshared.mode

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import dev.kc4ca.doomshared.DoomsharedApp
import dev.kc4ca.doomshared.settings.Prefs
import dev.kc4ca.doomshared.settings.probeSystemUiHook
import dev.kc4ca.doomshared.watcher.ShareWatcherService
import dev.kc4ca.doomshared.watcher.ShizukuDaemonController
import rikka.shizuku.Shizuku

/**
 * Single lifecycle and health-check coordinator for all 3 capture modes.
 *
 * Strict isolation:
 * - Switching to LSPOSED immediately stops BOTH [ShareWatcherService] and
 *   [ShizukuDaemonController].
 * - Switching to ROOT stops [ShizukuDaemonController] and runs [ShareWatcherService]
 *   with `su 0`.
 * - Switching to SHIZUKU runs EITHER the notification-free [ShizukuDaemonController]
 *   (`shizukuDaemonMode == true`) OR the FGS fallback [ShareWatcherService]
 *   (`shizukuDaemonMode == false`).
 * - Health checks NEVER invoke `su` when the active mode is SHIZUKU.
 */
object ModeCoordinator {

    sealed interface Health {
        data class Active(val detail: String? = null) : Health
        data class Pending(val reason: PendingReason, val detail: String? = null) : Health
    }

    enum class PendingReason {
        LSPOSED_NOT_HOOKED,
        ROOT_DENIED,
        ROOT_CONNECTING,
        SHIZUKU_NOT_INSTALLED,
        SHIZUKU_NOT_RUNNING,
        SHIZUKU_PERMISSION_REQUIRED,
        SHIZUKU_CONNECTING,
    }

    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

    /** Apply the persisted [Prefs.captureMode] & Shizuku daemon preference. */
    fun apply(context: Context) {
        val appCtx = context.applicationContext
        val prefs = Prefs.get(appCtx)
        when (prefs.captureMode) {
            CaptureMode.LSPOSED -> {
                ShareWatcherService.stop(appCtx)
                ShizukuDaemonController.stop(appCtx)
            }
            CaptureMode.ROOT -> {
                ShizukuDaemonController.stop(appCtx)
                ShareWatcherService.start(appCtx)
            }
            CaptureMode.SHIZUKU -> {
                if (prefs.shizukuDaemonMode) {
                    ShareWatcherService.stop(appCtx)
                    ShizukuDaemonController.ensureStarted(appCtx)
                } else {
                    ShizukuDaemonController.stop(appCtx)
                    ShareWatcherService.start(appCtx)
                }
            }
        }
    }

    /** Switch active mode cleanly and persist to `doomshared_remote`. */
    fun selectMode(context: Context, mode: CaptureMode) {
        val appCtx = context.applicationContext
        val prefs = Prefs.get(appCtx)
        val previous = prefs.captureMode
        if (previous == mode) {
            when (mode) {
                CaptureMode.LSPOSED -> return
                CaptureMode.ROOT -> {
                    val state = ShareWatcherService.state.value
                    if (state.activeMode == CaptureMode.ROOT && state.connected) return
                }
                CaptureMode.SHIZUKU -> {
                    if (prefs.shizukuDaemonMode && ShizukuDaemonController.state.value.connected) return
                    val state = ShareWatcherService.state.value
                    if (!prefs.shizukuDaemonMode && state.activeMode == CaptureMode.SHIZUKU && state.connected) return
                }
            }
        }
        prefs.captureMode = mode
        if (previous != mode) {
            ShareWatcherService.stop(appCtx)
            ShizukuDaemonController.stop(appCtx)
        }
        apply(appCtx)
    }

    /**
     * Mode-isolated health probe (blocking — call off Main).
     * Never runs `su` in SHIZUKU mode; never touches Shizuku in ROOT/LSPOSED mode.
     */
    fun probeHealth(context: Context, mode: CaptureMode): Health = when (mode) {
        CaptureMode.LSPOSED -> probeLsposed(context)
        CaptureMode.ROOT -> probeRoot(context)
        CaptureMode.SHIZUKU -> probeShizuku(context)
    }

    private fun probeLsposed(context: Context): Health {
        val mapped = probeSystemUiHook(context)
        val prefs = Prefs.get(context)
        if (mapped != null) {
            prefs.hookActive = mapped
            return if (mapped) Health.Active() else Health.Pending(PendingReason.LSPOSED_NOT_HOOKED)
        }
        return if (prefs.hookActive) Health.Active() else Health.Pending(PendingReason.LSPOSED_NOT_HOOKED)
    }

    private fun probeRoot(context: Context): Health {
        val hasSu = runCatching {
            val p = ProcessBuilder("su", "0", "id").redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            out.contains("uid=0")
        }.getOrDefault(false)

        if (!hasSu) {
            if (ShareWatcherService.state.value.activeMode == CaptureMode.ROOT) {
                ShareWatcherService.stop(context)
            }
            return Health.Pending(PendingReason.ROOT_DENIED)
        }

        val state = ShareWatcherService.state.value
        if (state.activeMode == CaptureMode.ROOT && state.connected) {
            return Health.Active(detail = "UID 0")
        }

        if (Prefs.get(context).captureMode == CaptureMode.ROOT) {
            ShareWatcherService.start(context)
        }
        return Health.Pending(PendingReason.ROOT_CONNECTING, state.detail)
    }

    private fun probeShizuku(context: Context): Health {
        val prefs = Prefs.get(context)
        if (prefs.shizukuDaemonMode) {
            val dState = ShizukuDaemonController.state.value
            if (dState.connected && dState.daemonRunning) {
                return Health.Active(detail = "Daemon · ${formatUid(dState.privilegedUid)}")
            }
        } else {
            val state = ShareWatcherService.state.value
            if (state.activeMode == CaptureMode.SHIZUKU && state.connected) {
                return Health.Active(detail = formatUid(state.privilegedUid))
            }
        }

        val installed = runCatching {
            context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            true
        }.getOrDefault(false)
        if (!installed) return Health.Pending(PendingReason.SHIZUKU_NOT_INSTALLED)

        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!binderAlive) return Health.Pending(PendingReason.SHIZUKU_NOT_RUNNING)

        val granted = runCatching {
            !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!granted) return Health.Pending(PendingReason.SHIZUKU_PERMISSION_REQUIRED)

        // Binder alive + permission granted → ensure active Shizuku engine is started.
        if (prefs.captureMode == CaptureMode.SHIZUKU) {
            apply(context)
        }
        val detail = if (prefs.shizukuDaemonMode) {
            ShizukuDaemonController.state.value.detail
        } else {
            ShareWatcherService.state.value.detail
        }
        return Health.Pending(PendingReason.SHIZUKU_CONNECTING, detail)
    }

    private fun formatUid(uid: Int): String = when (uid) {
        2000 -> "ADB"
        0 -> "Root"
        else -> "UID $uid"
    }

    /**
     * Try granting MANAGE_MEDIA silently using the currently selected privileged
     * mode ONLY (never uses `su` in SHIZUKU mode, never uses Shizuku in ROOT mode).
     */
    fun tryGrantManageMedia(context: Context): Boolean {
        val pkg = context.packageName
        val prefs = Prefs.get(context)
        return when (prefs.captureMode) {
            CaptureMode.LSPOSED -> false
            CaptureMode.SHIZUKU -> if (prefs.shizukuDaemonMode) {
                ShizukuDaemonController.grantManageMedia(pkg)
            } else {
                ShareWatcherService.grantManageMediaViaActiveTransport(pkg)
            }
            CaptureMode.ROOT -> {
                if (ShareWatcherService.grantManageMediaViaActiveTransport(pkg)) return true
                runCatching {
                    val p = ProcessBuilder("su", "0", "appops", "set", pkg, "MANAGE_MEDIA", "allow")
                        .redirectErrorStream(true)
                        .start()
                    p.inputStream.bufferedReader().readText()
                    p.waitFor() == 0
                }.getOrDefault(false)
            }
        }
    }

    /** True if the user muted the ongoing watcher notification channel in Android Settings. */
    fun isWatcherChannelMuted(context: Context): Boolean = runCatching {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = nm.getNotificationChannel(DoomsharedApp.CHANNEL_WATCHER)
        ch != null && ch.importance == NotificationManager.IMPORTANCE_NONE
    }.getOrDefault(false)

    /** Open Android's system settings page directly for the watcher notification channel. */
    fun openWatcherNotificationSettings(context: Context) {
        val intent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            putExtra(Settings.EXTRA_CHANNEL_ID, DoomsharedApp.CHANNEL_WATCHER)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }
}
