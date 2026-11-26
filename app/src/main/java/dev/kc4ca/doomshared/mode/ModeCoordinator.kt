package dev.kc4ca.doomshared.mode

import android.content.Context
import android.content.pm.PackageManager
import dev.kc4ca.doomshared.settings.Prefs
import dev.kc4ca.doomshared.settings.probeSystemUiHook
import dev.kc4ca.doomshared.watcher.ShareWatcherService
import rikka.shizuku.Shizuku

/**
 * Single lifecycle and health-check coordinator for all 3 capture modes.
 *
 * Strict isolation:
 * - Switching to LSPOSED immediately stops [ShareWatcherService].
 * - Switching to ROOT or SHIZUKU starts [ShareWatcherService] for that mode
 *   only; LSPosed is silenced via Gate 1 (remotePrefs) + Gate 2 (app receivers).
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

    /** Apply the persisted [Prefs.captureMode] to background services. */
    fun apply(context: Context) {
        val appCtx = context.applicationContext
        when (Prefs.get(appCtx).captureMode) {
            CaptureMode.LSPOSED -> ShareWatcherService.stop(appCtx)
            CaptureMode.ROOT, CaptureMode.SHIZUKU -> ShareWatcherService.start(appCtx)
        }
    }

    /** Switch active mode cleanly and persist to `doomshared_remote`. */
    fun selectMode(context: Context, mode: CaptureMode) {
        val appCtx = context.applicationContext
        val prefs = Prefs.get(appCtx)
        val previous = prefs.captureMode
        if (previous == mode) {
            val state = ShareWatcherService.state.value
            if (mode == CaptureMode.LSPOSED || (state.activeMode == mode && state.connected)) {
                return
            }
        }
        prefs.captureMode = mode
        if (previous != mode) {
            // Stop existing watcher cleanly before (re)starting for the new mode.
            ShareWatcherService.stop(appCtx)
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
        // Always probe `su 0 id` live so revoking root in KernelSU/Magisk is
        // detected immediately even if an older logcat child is still open.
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

        // Root is granted right now; ensure the watcher connects automatically
        // without asking the user to press any retry/restart button.
        if (Prefs.get(context).captureMode == CaptureMode.ROOT) {
            ShareWatcherService.start(context)
        }
        return Health.Pending(PendingReason.ROOT_CONNECTING, state.detail)
    }

    private fun probeShizuku(context: Context): Health {
        val state = ShareWatcherService.state.value
        if (state.activeMode == CaptureMode.SHIZUKU && state.connected) {
            val uidLabel = when (state.privilegedUid) {
                2000 -> "ADB (UID 2000)"
                0 -> "Root (UID 0)"
                else -> "UID ${state.privilegedUid}"
            }
            return Health.Active(detail = uidLabel)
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

        return Health.Pending(PendingReason.SHIZUKU_CONNECTING, state.detail)
    }

    /**
     * Try granting MANAGE_MEDIA silently using the currently selected privileged
     * mode ONLY (never uses `su` in SHIZUKU mode, never uses Shizuku in ROOT mode).
     */
    fun tryGrantManageMedia(context: Context): Boolean {
        val pkg = context.packageName
        return when (Prefs.get(context).captureMode) {
            CaptureMode.LSPOSED -> false
            CaptureMode.SHIZUKU -> ShareWatcherService.grantManageMediaViaActiveTransport(pkg)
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
}
