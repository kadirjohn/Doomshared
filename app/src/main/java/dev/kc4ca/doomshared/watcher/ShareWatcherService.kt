package dev.kc4ca.doomshared.watcher

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.provider.MediaStore
import android.util.Log
import dev.kc4ca.doomshared.DoomsharedApp
import dev.kc4ca.doomshared.R
import dev.kc4ca.doomshared.mode.CaptureMode
import dev.kc4ca.doomshared.session.CaptureKind
import dev.kc4ca.doomshared.session.MediaIdentity
import dev.kc4ca.doomshared.session.ShareSession
import dev.kc4ca.doomshared.settings.Prefs
import dev.kc4ca.doomshared.settings.SettingsActivity
import dev.kc4ca.doomshared.share.ShareSessionDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors

/**
 * Lightweight background foreground service that hosts the privileged share
 * event watcher when the user selects [CaptureMode.ROOT] or [CaptureMode.SHIZUKU].
 *
 * Strictly stops itself if [Prefs.captureMode] is [CaptureMode.LSPOSED].
 */
class ShareWatcherService : Service() {

    data class RuntimeState(
        val activeMode: CaptureMode? = null,
        val connected: Boolean = false,
        val privilegedUid: Int = -1,
        val detail: String? = null,
    )

    private var transport: WatcherTransport? = null
    private var tracker: ShareStreamTracker? = null

    /** Serial executor so log lines from AIDL oneway callbacks stay strictly ordered. */
    private val eventExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "doomshared-event-tracker").apply { isDaemon = true }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val selectedMode = Prefs.get(this).captureMode
        if (selectedMode == CaptureMode.LSPOSED) {
            Log.i(TAG, "stopping watcher: active mode is LSPOSED")
            teardownTransport()
            stopSelf()
            return START_NOT_STICKY
        }

        promoteForeground(selectedMode)

        // Already running for this exact mode and connected → keep as-is.
        val currentTransport = transport
        if (currentTransport != null && currentTransport.mode == selectedMode && _state.value.connected) {
            return START_STICKY
        }

        startForMode(selectedMode)
        return START_STICKY
    }

    override fun onDestroy() {
        teardownTransport()
        eventExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun startForMode(mode: CaptureMode) {
        teardownTransport()
        _state.value = RuntimeState(activeMode = mode, connected = false, detail = "starting")

        val newTransport: WatcherTransport = when (mode) {
            CaptureMode.ROOT -> RootWatcherTransport()
            CaptureMode.SHIZUKU -> ShizukuWatcherTransport(applicationContext)
            CaptureMode.LSPOSED -> return
        }

        val newTracker = ShareStreamTracker(
            snapshotGrants = {
                UriPermissionsParser.parse(newTransport.dumpActivityPermissions())
            },
            isSystemUiOwnedMedia = { uri -> isSystemUiOwnedMedia(uri) },
            onShareResolved = { resolved -> deliverResolvedShare(mode, resolved) },
            log = { msg -> Log.i(TAG, "[${mode.logTag}] $msg") },
        )

        transport = newTransport
        tracker = newTracker
        activeTransportRef = newTransport

        newTransport.start(
            onLine = { line ->
                val event = EventsLogParser.parseLine(line) ?: return@start
                eventExecutor.execute {
                    runCatching { newTracker.onEvent(event) }
                        .onFailure { Log.w(TAG, "[${mode.logTag}] tracker error: ${it.message}") }
                }
            },
            onStateChanged = { connected, uid, detail ->
                _state.value = RuntimeState(
                    activeMode = mode,
                    connected = connected,
                    privilegedUid = uid,
                    detail = detail,
                )
            },
        )
    }

    private fun teardownTransport() {
        activeTransportRef = null
        runCatching { transport?.stop() }
        transport = null
        tracker = null
        _state.value = RuntimeState()
    }

    private fun deliverResolvedShare(mode: CaptureMode, resolved: ShareStreamTracker.ResolvedShare) {
        // Double-check mode hasn't changed while in flight.
        if (Prefs.get(this).captureMode != mode) {
            Log.i(TAG, "[${mode.logTag}] dropped resolved share; mode switched")
            return
        }

        val uri = runCatching { Uri.parse(resolved.uri) }.getOrNull() ?: return
        val volume = uri.pathSegments.firstOrNull { seg ->
            seg != "video" && seg != "images" && seg != "media"
        } ?: "external"

        val session = ShareSession(
            id = resolved.sessionId,
            source = MediaIdentity(
                uri = uri,
                userHash = Process.myUserHandle().hashCode(),
                volume = volume,
                mimeType = resolved.mimeType,
            ),
            kind = if (resolved.isVideo) CaptureKind.SCREEN_RECORDING else CaptureKind.SCREENSHOT,
            startedAt = System.currentTimeMillis(),
        )

        val started = ShareSessionDispatcher.onShareStarted(applicationContext, session, mode)
        if (!started) return

        ShareSessionDispatcher.onTargetOpened(
            context = applicationContext,
            sessionId = session.id,
            uriString = resolved.uri,
            copyServed = false,
            source = mode,
            targetPackage = resolved.targetPackage,
        )
    }

    /**
     * Secondary verification when `sysui_multi_action` caller hasn't arrived
     * yet (e.g. very fast user tap or OEM ROM): checks if the exact MediaStore
     * row is owned by `com.android.systemui` (both AOSP screenshots and screen
     * recordings carry `owner_package_name = com.android.systemui`).
     */
    private fun isSystemUiOwnedMedia(uriString: String): Boolean = runCatching {
        val uri = Uri.parse(uriString)
        contentResolver.query(
            uri,
            arrayOf(
                MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
                MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.DATE_ADDED,
            ),
            null, null, null,
        )?.use { c ->
            if (!c.moveToFirst()) return@use false
            val owner = c.getString(0)
            if (owner == ShareStreamTracker.SYSTEMUI_PACKAGE) return@use true
            // Some OEMs store screenshots without OWNER_PACKAGE_NAME set to
            // systemui; accept only freshly created items (<= 120s) inside
            // Pictures/Screenshots/ or Movies/Screenrecords/ when owner is null.
            if (owner.isNullOrBlank()) {
                val relPath = c.getString(1).orEmpty().lowercase()
                val dateAddedSec = c.getLong(2)
                val ageSec = (System.currentTimeMillis() / 1000L) - dateAddedSec
                val isCaptureDir = relPath.contains("screenshot") || relPath.contains("screenrecord")
                return@use isCaptureDir && ageSec in -5..120
            }
            false
        } ?: false
    }.getOrDefault(false)

    private fun promoteForeground(mode: CaptureMode) {
        val openSettings = PendingIntent.getActivity(
            this,
            0,
            Intent(this, SettingsActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val modeLabel = when (mode) {
            CaptureMode.ROOT -> getString(R.string.mode_root_label)
            CaptureMode.SHIZUKU -> getString(R.string.mode_shizuku_label)
            CaptureMode.LSPOSED -> getString(R.string.mode_lsposed_label)
        }
        val notif = Notification.Builder(this, DoomsharedApp.CHANNEL_WATCHER)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentTitle(getString(R.string.watcher_notif_title, modeLabel))
            .setContentText(getString(R.string.watcher_notif_text))
            .setContentIntent(openSettings)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    companion object {
        private const val TAG = "Doomshared.WatcherSvc"
        private const val NOTIF_ID = 4201

        private val _state = MutableStateFlow(RuntimeState())
        val state: StateFlow<RuntimeState> = _state.asStateFlow()

        @Volatile
        private var activeTransportRef: WatcherTransport? = null

        fun start(context: Context) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, ShareWatcherService::class.java)
            runCatching {
                appCtx.startForegroundService(intent)
            }.onFailure {
                Log.w(TAG, "startForegroundService failed: ${it.message}")
            }
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            runCatching {
                appCtx.stopService(Intent(appCtx, ShareWatcherService::class.java))
            }
            _state.value = RuntimeState()
        }

        /** Grant MANAGE_MEDIA using the currently active Root or Shizuku transport. */
        fun grantManageMediaViaActiveTransport(packageName: String): Boolean =
            activeTransportRef?.grantManageMedia(packageName) == true
    }
}
