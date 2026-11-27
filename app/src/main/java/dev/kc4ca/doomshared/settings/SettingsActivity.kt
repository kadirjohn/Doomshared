package dev.kc4ca.doomshared.settings

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FormatSize
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SettingsApplications
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Timelapse
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.ZoomOutMap
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.layout

import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import dev.kc4ca.doomshared.settings.AppLocale.findActivity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.draw.rotate
import androidx.compose.animation.core.tween
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.kc4ca.doomshared.R
import dev.kc4ca.doomshared.bubble.HoldPanelView
import dev.kc4ca.doomshared.mode.CaptureMode
import dev.kc4ca.doomshared.mode.ModeCoordinator
import dev.kc4ca.doomshared.watcher.ShareWatcherService
import dev.kc4ca.doomshared.watcher.ShizukuDaemonController
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku

class SettingsActivity : ComponentActivity() {

    private var activeLocaleTag by mutableStateOf(AppLocale.TAG_TR)
    private var configEpoch by mutableStateOf(0)

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        activeLocaleTag = AppLocale.currentTag(this)
        enableEdgeToEdge()
        requestEssentialPermissionsIfNeeded()
        setContent {
            val localizedContext = remember(activeLocaleTag, configEpoch) {
                AppLocale.createLocalizedContext(this@SettingsActivity, activeLocaleTag)
            }
            CompositionLocalProvider(
                LocalContext provides localizedContext,
                LocalConfiguration provides localizedContext.resources.configuration,
            ) {
                DoomsharedTheme {
                    SettingsScreen(
                        activeLocale = activeLocaleTag,
                        onSelectLocale = { tag ->
                            activeLocaleTag = AppLocale.apply(this@SettingsActivity, tag)
                        },
                    )
                }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        activeLocaleTag = AppLocale.currentTag(this)
        configEpoch++
    }

    override fun onPause() {
        super.onPause()
        // Never leave the size preview floating above other apps.
        SizePreviewOverlay.hide()
    }

    override fun onDestroy() {
        super.onDestroy()
        SizePreviewOverlay.hide()
    }

    /**
     * First-run LSPosed check (owner request): whether the environment can
     * actually host the module. Cheap peek — `su -c id` returning uid 0
     * means KernelSU/Magisk + a shell path for our SystemUI restart.
     */
    fun hasRootAccess(): Boolean = runCatching {
        val p = ProcessBuilder("su", "0", "id")
            .redirectErrorStream(true)
            .start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        out.contains("uid=0")
    }.getOrDefault(false)

    /**
     * Capture-share copy + MediaStore row verification need READ_MEDIA_IMAGES
     * + READ_MEDIA_VIDEO at runtime. Without them every session degrades to
     * plain-share (source kept — safe, but the product does nothing).
     */
    private fun requestEssentialPermissionsIfNeeded() {
        val wanted = buildList {
            if (Build.VERSION.SDK_INT >= 33) {
                add(Manifest.permission.READ_MEDIA_IMAGES)
                add(Manifest.permission.READ_MEDIA_VIDEO)
                add(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }.filter {
            checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (wanted.isNotEmpty()) {
            requestPermissions(wanted.toTypedArray(), REQ_MEDIA)
        }
    }

    companion object {
        private const val REQ_MEDIA = 100
    }
}

/** The copy-keep options (redesign A6 + owner request): 0 = no copy at all
 *  ("Kapalı" — manual long-press deletes immediately, as before; auto
 *  mode needs the served copy so it stays off with Kapalı). */
val COPY_KEEP_OPTIONS = longArrayOf(0, 30_000, 60_000, 300_000, 900_000)

/** One-shot flags for the first-run checks (per process). */
private var firstRunShown = false

/** How recent a module event proves the hook is live (A2): the ping is
 *  sent at every SystemUI/resolver injection — in practice after each
 *  restart — so a 24h window keeps the card truthful between them. */

/**
 * REAL-TIME hook probe (owner's design, replacing every staleness window):
 * the app has root, so it asks the OS directly — is our module APK mapped
 * into the RUNNING SystemUI process's address space right now? That is the
 * definition of "hook is live": Vector injected us or it didn't. Measured
 * live on the owner's device: two base.apk mappings present while hooked.
 *
 * Returns true (mapped), false (not mapped / systemui missing), or null
 * when the probe could not run (no root) — caller then keeps the last
 * verdict instead of guessing.
 */
fun probeSystemUiHook(ctx: android.content.Context): Boolean? {
    return runCatching {
        val p = ProcessBuilder(
            "su", "0", "sh", "-c",
            "pid=\$(pidof com.android.systemui); [ -n \"\$pid\" ] || exit 2; grep -q doomshared /proc/\$pid/maps",
        )
            .redirectErrorStream(true)
            .start()
        p.inputStream.bufferedReader().readText()
        p.waitFor()
        when (p.exitValue()) {
            0 -> true    // mapped into running SystemUI
            1 -> false   // SystemUI running, module NOT mapped
            else -> null // su denied or SystemUI unavailable
        }
    }.getOrNull()
}

/** One-time migration: snap a legacy slider value to the nearest option. */
fun snapCopyKeep(ms: Long): Long =
    COPY_KEEP_OPTIONS.minBy { kotlin.math.abs(it - ms) }

/** Value formats on slider rows. */
enum class SliderFormats { MS, SECONDS, PERCENT }


fun formatSlider(ctx: android.content.Context, value: Float, format: SliderFormats): String = when (format) {
    SliderFormats.MS -> ctx.getString(dev.kc4ca.doomshared.R.string.unit_ms, value.toInt())
    SliderFormats.SECONDS -> {
        val s = value / 1000f
        if (s >= 60f && s.rem(60f) == 0f) ctx.getString(
            dev.kc4ca.doomshared.R.string.unit_minutes, s.toInt() / 60,
        ) else ctx.getString(dev.kc4ca.doomshared.R.string.unit_seconds, s.toInt())
    }
    SliderFormats.PERCENT -> "%${value.toInt()}"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    activeLocale: String,
    onSelectLocale: (String) -> Unit,
) {
    val ctx = LocalContext.current
    val prefs = remember { Prefs.get(ctx) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(
        androidx.compose.material3.rememberTopAppBarState(),
    )

    // ---------------------------------------------------- state
    var captureMode by remember { mutableStateOf(prefs.captureMode) }
    var autoScreens by remember { mutableStateOf(prefs.autoScreenshots) }
    var autoVideo by remember { mutableStateOf(prefs.autoRecordings) }
    var fullAutoMode by remember {
        val valid = prefs.fullAutoMode && (prefs.autoScreenshots || prefs.autoRecordings)
        if (prefs.fullAutoMode && !valid) {
            prefs.fullAutoMode = false
            prefs.bubbleManualMode = prefs.bubbleBeforeFullAuto
        }
        mutableStateOf(valid)
    }
    var bubbleMode by remember { mutableStateOf(if (fullAutoMode) false else prefs.bubbleManualMode) }
    var holdMs by remember { mutableStateOf(prefs.holdThresholdMs.toFloat()) }
    var bubbleTimeout by remember { mutableStateOf(prefs.bubbleTimeoutMs.toFloat()) }
    var panelScale by remember { mutableStateOf(prefs.panelScalePercent) }
    var iconScale by remember { mutableStateOf(prefs.iconScalePercent) }
    var copyKeepMs by remember { mutableStateOf(snapCopyKeep(prefs.copyKeepMs)) }
    var shizukuDaemonMode by remember { mutableStateOf(prefs.shizukuDaemonMode) }
    var shizukuHideNotif by remember {
        mutableStateOf(if (prefs.shizukuDaemonMode) false else prefs.shizukuHideNotifFallback)
    }

    // Restart via menu or status card (LSPosed mode only)
    var restartBusy by remember { mutableStateOf(false) }

    // Auto-enable confirm dialogs (A8) + full-auto prerequisite dialog
    var pendingAutoShot by remember { mutableStateOf(false) }
    var pendingAutoVideo by remember { mutableStateOf(false) }
    var showFullAutoReqDialog by remember { mutableStateOf(false) }

    // Permissions re-read on every ON_RESUME (A9); mode health re-reads with it
    var uiVersion by remember { mutableStateOf(0) }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) uiVersion++
        }
        val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { _, _ ->
            if (prefs.captureMode == CaptureMode.SHIZUKU) {
                ModeCoordinator.apply(ctx)
            }
            uiVersion++
        }
        val shizukuBinderListener = Shizuku.OnBinderReceivedListener {
            if (prefs.captureMode == CaptureMode.SHIZUKU) {
                ModeCoordinator.apply(ctx)
            }
            uiVersion++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        runCatching {
            Shizuku.addRequestPermissionResultListener(shizukuPermListener)
            Shizuku.addBinderReceivedListener(shizukuBinderListener)
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            runCatching {
                Shizuku.removeRequestPermissionResultListener(shizukuPermListener)
                Shizuku.removeBinderReceivedListener(shizukuBinderListener)
            }
        }
    }

    // Live runtime state of the Root/Shizuku watchers (FGS & Daemon).
    val watcherState by ShareWatcherService.state.collectAsState()
    val daemonState by ShizukuDaemonController.state.collectAsState()

    // Mode-isolated health probe (never calls `su` when SHIZUKU is selected).
    var modeHealth by remember {
        mutableStateOf<ModeCoordinator.Health>(
            ModeCoordinator.Health.Pending(ModeCoordinator.PendingReason.LSPOSED_NOT_HOOKED),
        )
    }

    fun runHealthProbe(mode: CaptureMode = captureMode) {
        scope.launch {
            val fresh = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                ModeCoordinator.probeHealth(ctx, mode)
            }
            modeHealth = fresh
        }
    }

    LaunchedEffect(uiVersion, captureMode, watcherState, daemonState, shizukuDaemonMode) {
        runHealthProbe(captureMode)
    }

    fun showSnack(msg: String) {
        scope.launch { snackbar.showSnackbar(msg) }
    }

    /** Show the confirmation dialog instead of restarting directly. */
    var showRestartDialog by remember { mutableStateOf(false) }

    fun restart() {
        showRestartDialog = false
        dev.kc4ca.doomshared.debug.DebugLog.beginSession(
            ctx,
            "restart-" + System.currentTimeMillis(),
            mode = captureMode.logTag,
        )
        restartSystemUi(ctx) { busy, msg ->
            restartBusy = busy
            msg?.let { showSnack(it) }
            if (!busy) {
                runHealthProbe(CaptureMode.LSPOSED)
            }
        }
    }

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        snackbarHost = { SnackbarHost(snackbar) },
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            LargeTopAppBar(
                title = { Text(stringResource(R.string.settings_title)) },
                scrollBehavior = scrollBehavior,
                colors = TopAppBarDefaults.largeTopAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
                actions = {
                    if (captureMode == CaptureMode.LSPOSED) {
                        IconButton(onClick = { showRestartDialog = true }, enabled = !restartBusy) {
                            Icon(
                                Icons.Rounded.Refresh,
                                contentDescription = stringResource(
                                    R.string.settings_restart_systemui,
                                ),
                            )
                        }
                    }
                    LanguagePillAction(
                        currentTag = activeLocale,
                        onSelect = onSelectLocale,
                    )
                },
            )
        },
    ) { inner ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(inner)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Text(
                stringResource(R.string.settings_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 32.dp, vertical = 4.dp),
            )

            ModeSelectorSection(
                selected = captureMode,
                onSelect = { next ->
                    captureMode = next
                    ModeCoordinator.selectMode(ctx, next)
                    runHealthProbe(next)
                },
            )

            ModeStatusCard(
                mode = captureMode,
                health = modeHealth,
                busy = restartBusy,
                onRestartSystemUi = { restart() },
                onGrantShizuku = {
                    runCatching { Shizuku.requestPermission(101) }
                        .onFailure { showSnack(it.message ?: "Shizuku") }
                },
                onOpenShizuku = {
                    val launch = ctx.packageManager.getLaunchIntentForPackage(
                        ModeCoordinator.SHIZUKU_PACKAGE,
                    )
                    if (launch != null) {
                        ctx.startActivity(launch)
                    } else {
                        showSnack(ctx.getString(R.string.status_shizuku_not_installed_title))
                    }
                },
            )

            Section(stringResource(R.string.settings_manuel_section)) {
                ToggleRow(
                    icon = Icons.Rounded.TouchApp,
                    title = stringResource(R.string.settings_enable_bubble),
                    subtitle = stringResource(
                        if (fullAutoMode) R.string.settings_enable_bubble_disabled_by_auto
                        else R.string.settings_enable_bubble_sub,
                    ),
                    checked = if (fullAutoMode) false else bubbleMode,
                    enabled = !fullAutoMode,
                    onChecked = { v ->
                        bubbleMode = v
                        prefs.bubbleManualMode = v
                    },
                    isGroupFirst = true,
                    isGroupLast = true,
                )
            }

            Section(stringResource(R.string.settings_timing_section)) {
                SliderRow(
                ctx,
                    icon = Icons.Rounded.Timer,
                    title = stringResource(R.string.settings_hold_threshold),
                    value = holdMs,
                    range = 250f..1500f,
                    step = 50f,
                    format = SliderFormats.MS,
                    isGroupFirst = true,
                    isGroupLast = false,
                ) { v ->
                    holdMs = v
                    prefs.holdThresholdMs = v.toLong()
                }
                SliderRow(
                ctx,
                    icon = Icons.Rounded.Timelapse,
                    title = stringResource(R.string.settings_bubble_timeout),
                    value = bubbleTimeout,
                    range = 5_000f..30_000f,
                    step = 1_000f,
                    format = SliderFormats.SECONDS,
                    isGroupFirst = false,
                    isGroupLast = true,
                ) { v ->
                    bubbleTimeout = v
                    prefs.bubbleTimeoutMs = v.toLong()
                }
            }

            Section(stringResource(R.string.settings_size_section)) {
                SliderRow(
                ctx,
                    icon = Icons.Rounded.ZoomOutMap,
                    title = stringResource(R.string.settings_panel_size),
                    value = panelScale.toFloat(),
                    range = HoldPanelView.MIN_SCALE_PERCENT.toFloat()..
                        HoldPanelView.MAX_SCALE_PERCENT.toFloat(),
                    step = 5f,
                    format = SliderFormats.PERCENT,
                    isGroupFirst = true,
                    isGroupLast = false,
                ) { v ->
                    val snapped = (v.toInt() / 5) * 5
                    panelScale = snapped
                    prefs.panelScalePercent = snapped
                    SizePreviewOverlay.update(ctx, snapped, iconScale)
                }
                SliderRow(
                ctx,
                    icon = Icons.Rounded.FormatSize,
                    title = stringResource(R.string.settings_icon_size),
                    value = iconScale.toFloat(),
                    range = HoldPanelView.MIN_SCALE_PERCENT.toFloat()..
                        HoldPanelView.MAX_SCALE_PERCENT.toFloat(),
                    step = 5f,
                    format = SliderFormats.PERCENT,
                    isGroupFirst = false,
                    isGroupLast = true,
                ) { v ->
                    val snapped = (v.toInt() / 5) * 5
                    iconScale = snapped
                    prefs.iconScalePercent = snapped
                    SizePreviewOverlay.update(ctx, panelScale, snapped)
                }
            }

            Section(stringResource(R.string.settings_auto_section)) {
                fun disableFullAutoIfEmpty(nextShot: Boolean, nextVideo: Boolean) {
                    if (!nextShot && !nextVideo && fullAutoMode) {
                        fullAutoMode = false
                        prefs.fullAutoMode = false
                        val restored = prefs.bubbleBeforeFullAuto
                        bubbleMode = restored
                        prefs.bubbleManualMode = restored
                    }
                }
                ToggleRow(
                    icon = Icons.Rounded.PhotoLibrary,
                    iconError = true,
                    title = stringResource(R.string.settings_auto_screenshot),
                    checked = autoScreens,
                    onChecked = { v ->
                        if (v) pendingAutoShot = true
                        else {
                            autoScreens = false
                            prefs.autoScreenshots = false
                            disableFullAutoIfEmpty(false, autoVideo)
                        }
                    },
                    isGroupFirst = true,
                    isGroupLast = false,
                )
                ToggleRow(
                    icon = Icons.Rounded.Videocam,
                    iconError = true,
                    title = stringResource(R.string.settings_auto_video),
                    checked = autoVideo,
                    onChecked = { v ->
                        if (v) pendingAutoVideo = true
                        else {
                            autoVideo = false
                            prefs.autoRecordings = false
                            disableFullAutoIfEmpty(autoScreens, false)
                        }
                    },
                    isGroupFirst = false,
                    isGroupLast = false,
                )
                // Delay lives under Auto mode where it belongs mentally.
                SegmentedItem(
                    ctx,
                    icon = Icons.Rounded.HourglassTop,
                    title = stringResource(R.string.settings_copy_keep),
                    options = COPY_KEEP_OPTIONS,
                    selectedMs = copyKeepMs,
                    isGroupLast = false,
                    onSelect = { ms ->
                        copyKeepMs = ms
                        prefs.copyKeepMs = ms
                    },
                )
                ToggleRow(
                    icon = Icons.Rounded.VisibilityOff,
                    iconError = true,
                    title = stringResource(R.string.settings_full_auto_title),
                    subtitle = stringResource(R.string.settings_full_auto_sub),
                    checked = fullAutoMode,
                    onChecked = { enabled ->
                        if (enabled) {
                            if (!autoScreens && !autoVideo) {
                                showFullAutoReqDialog = true
                            } else {
                                prefs.bubbleBeforeFullAuto = bubbleMode
                                fullAutoMode = true
                                prefs.fullAutoMode = true
                                bubbleMode = false
                                prefs.bubbleManualMode = false
                            }
                        } else {
                            fullAutoMode = false
                            prefs.fullAutoMode = false
                            val restored = prefs.bubbleBeforeFullAuto
                            bubbleMode = restored
                            prefs.bubbleManualMode = restored
                        }
                    },
                    isGroupFirst = false,
                    isGroupLast = true,
                )
            }

            PermissionsSection(
                version = uiVersion,
                localeKey = activeLocale,
                captureMode = captureMode,
                onPrivilegedMediaGrant = {
                    scope.launch {
                        val granted = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            ModeCoordinator.tryGrantManageMedia(ctx)
                        }
                        if (granted) {
                            uiVersion++
                        } else if (Build.VERSION.SDK_INT >= 30) {
                            ctx.startActivity(
                                Intent(
                                    Settings.ACTION_REQUEST_MANAGE_MEDIA,
                                    Uri.parse("package:${ctx.packageName}"),
                                ),
                            )
                        }
                    }
                },
            )

            SettingsDebugLogs(version = uiVersion)

            androidx.compose.animation.AnimatedVisibility(
                visible = captureMode == CaptureMode.SHIZUKU,
                enter = androidx.compose.animation.expandVertically(tween(220)) +
                    androidx.compose.animation.fadeIn(tween(220)),
                exit = androidx.compose.animation.shrinkVertically(tween(220)) +
                    androidx.compose.animation.fadeOut(tween(180)),
            ) {
                ShizukuAdvancedSection(
                    version = uiVersion,
                    relyOnShizuku = shizukuDaemonMode,
                    hideNotifFallback = shizukuHideNotif,
                    onRelyChange = { enabled ->
                        shizukuDaemonMode = enabled
                        prefs.shizukuDaemonMode = enabled
                        if (enabled) {
                            shizukuHideNotif = false
                            prefs.shizukuHideNotifFallback = false
                        }
                        ModeCoordinator.apply(ctx)
                        runHealthProbe(CaptureMode.SHIZUKU)
                    },
                    onHideNotifChange = { enabled ->
                        shizukuHideNotif = enabled
                        prefs.shizukuHideNotifFallback = enabled
                        if (enabled) {
                            shizukuDaemonMode = false
                            prefs.shizukuDaemonMode = false
                            ModeCoordinator.apply(ctx)
                            if (!ModeCoordinator.isWatcherChannelMuted(ctx)) {
                                ModeCoordinator.openWatcherNotificationSettings(ctx)
                            }
                        } else {
                            ModeCoordinator.apply(ctx)
                        }
                        runHealthProbe(CaptureMode.SHIZUKU)
                    },
                )
            }

            Spacer(Modifier.size(24.dp))
        }
    }

    // First-run onboarding: ONLY applies when LSPOSED is selected (never probes
    // `su` or shows LSPosed prompts when the user is running Root or Shizuku).
    var showOnboarding by remember { mutableStateOf(false) }
    var rootMissing by remember { mutableStateOf(false) }
    LaunchedEffect(uiVersion, captureMode) {
        if (captureMode != CaptureMode.LSPOSED) return@LaunchedEffect
        val prefsNow = Prefs.get(ctx)
        if (!firstRunShown && !prefsNow.hookActive) {
            firstRunShown = true
            showOnboarding = true
        } else if (!firstRunShown && prefsNow.hookActive) {
            firstRunShown = true
            val hasRoot = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                (ctx.findActivity() as? SettingsActivity)?.hasRootAccess() ?: false
            }
            if (!hasRoot) rootMissing = true
        }
    }

    if (showRestartDialog) {
        AlertDialog(
            onDismissRequest = { showRestartDialog = false },
            title = { Text(stringResource(R.string.settings_restart_systemui)) },
            text = { Text(stringResource(R.string.settings_restart_dialog_text)) },
            confirmButton = {
                TextButton(onClick = { restart() }, enabled = !restartBusy) {
                    Text(stringResource(R.string.settings_restart_systemui))
                }
            },
            dismissButton = {
                TextButton(onClick = { showRestartDialog = false }) {
                    Text(stringResource(R.string.settings_auto_dialog_cancel))
                }
            },
        )
    }

    if (showOnboarding) {
        AlertDialog(
            onDismissRequest = { showOnboarding = false },
            title = { Text(stringResource(R.string.status_pending_title)) },
            text = { Text(stringResource(R.string.status_pending_text)) },
            confirmButton = {
                TextButton(onClick = { showOnboarding = false }) {
                    Text(stringResource(R.string.settings_auto_dialog_cancel))
                }
            },
        )
    }
    if (rootMissing) {
        AlertDialog(
            onDismissRequest = { rootMissing = false },
            title = { Text(stringResource(R.string.root_missing_title)) },
            text = { Text(stringResource(R.string.root_missing_text)) },
            confirmButton = {
                TextButton(onClick = { rootMissing = false }) {
                    Text(stringResource(R.string.settings_auto_dialog_cancel))
                }
            },
        )
    }

    if (pendingAutoShot) {
        AutoEnableDialog(
            text = stringResource(R.string.settings_auto_dialog_text_shot),
            onConfirm = {
                autoScreens = true
                prefs.autoScreenshots = true
                pendingAutoShot = false
            },
            onDismiss = { pendingAutoShot = false },
        )
    }
    if (pendingAutoVideo) {
        AutoEnableDialog(
            text = stringResource(R.string.settings_auto_dialog_text_video),
            onConfirm = {
                autoVideo = true
                prefs.autoRecordings = true
                pendingAutoVideo = false
            },
            onDismiss = { pendingAutoVideo = false },
        )
    }

    if (showFullAutoReqDialog) {
        FullAutoRequireDialog(
            onConfirm = { pickShot, pickVideo ->
                if (pickShot) {
                    autoScreens = true
                    prefs.autoScreenshots = true
                }
                if (pickVideo) {
                    autoVideo = true
                    prefs.autoRecordings = true
                }
                if (pickShot || pickVideo) {
                    prefs.bubbleBeforeFullAuto = bubbleMode
                    fullAutoMode = true
                    prefs.fullAutoMode = true
                    bubbleMode = false
                    prefs.bubbleManualMode = false
                }
                showFullAutoReqDialog = false
            },
            onDismiss = { showFullAutoReqDialog = false },
        )
    }
}

@Composable
fun LanguagePillAction(
    currentTag: String,
    onSelect: (String) -> Unit,
) {
    val isTr = currentTag == AppLocale.TAG_TR
    var menuOpen by remember { mutableStateOf(false) }

    Box(Modifier.padding(end = 8.dp)) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(50),
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .clickable { menuOpen = true },
        ) {
            Row(
                Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    painter = painterResource(if (isTr) R.drawable.ic_flag_tr else R.drawable.ic_flag_us),
                    contentDescription = stringResource(R.string.lang_switch_desc),
                    tint = Color.Unspecified,
                    modifier = Modifier.size(width = 20.dp, height = 14.dp),
                )
                Text(
                    stringResource(if (isTr) R.string.lang_tr_short else R.string.lang_en_short),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }

        DropdownMenu(
            expanded = menuOpen,
            onDismissRequest = { menuOpen = false },
            shape = RoundedCornerShape(16.dp),
        ) {
            listOf(
                Triple(AppLocale.TAG_EN, R.drawable.ic_flag_us, R.string.lang_en_short),
                Triple(AppLocale.TAG_TR, R.drawable.ic_flag_tr, R.string.lang_tr_short),
            ).forEach { (tag, flagRes, labelRes) ->
                val selected = currentTag == tag
                DropdownMenuItem(
                    leadingIcon = {
                        Icon(
                            painter = painterResource(flagRes),
                            contentDescription = null,
                            tint = Color.Unspecified,
                            modifier = Modifier.size(width = 22.dp, height = 16.dp),
                        )
                    },
                    text = {
                        Text(
                            stringResource(labelRes),
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        )
                    },
                    trailingIcon = if (selected) {
                        {
                            Icon(
                                Icons.Rounded.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    } else null,
                    onClick = {
                        menuOpen = false
                        if (!selected) onSelect(tag)
                    },
                )
            }
        }
    }
}

// ------------------------------------------------------------ A2: mode selector + status card

@Composable
fun ModeSelectorSection(
    selected: CaptureMode,
    onSelect: (CaptureMode) -> Unit,
) {
    val modes = listOf(CaptureMode.LSPOSED, CaptureMode.ROOT, CaptureMode.SHIZUKU)
    Section(stringResource(R.string.settings_mode_section)) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            shape = RoundedCornerShape(24.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                modes.forEachIndexed { i, mode ->
                    val isSelected = mode == selected
                    val shape = when (i) {
                        0 -> RoundedCornerShape(
                            topStart = 20.dp, bottomStart = 20.dp,
                            topEnd = 8.dp, bottomEnd = 8.dp,
                        )
                        modes.lastIndex -> RoundedCornerShape(
                            topStart = 8.dp, bottomStart = 8.dp,
                            topEnd = 20.dp, bottomEnd = 20.dp,
                        )
                        else -> RoundedCornerShape(8.dp)
                    }
                    val label = when (mode) {
                        CaptureMode.LSPOSED -> stringResource(R.string.mode_lsposed_label)
                        CaptureMode.ROOT -> stringResource(R.string.mode_root_label)
                        CaptureMode.SHIZUKU -> stringResource(R.string.mode_shizuku_label)
                    }
                    Surface(
                        shape = shape,
                        color = if (isSelected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surfaceContainerHighest,
                        contentColor = if (isSelected) MaterialTheme.colorScheme.onPrimary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .weight(1f)
                            .clip(shape)
                            .clickable { onSelect(mode) },
                    ) {
                        Text(
                            label,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            modifier = Modifier.padding(vertical = 12.dp),
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun ModeStatusCard(
    mode: CaptureMode,
    health: ModeCoordinator.Health,
    busy: Boolean,
    onRestartSystemUi: () -> Unit,
    onGrantShizuku: () -> Unit,
    onOpenShizuku: () -> Unit,
) {
    val active = health is ModeCoordinator.Health.Active
    val dark = androidx.compose.foundation.isSystemInDarkTheme()
    val (cardColor, onCardColor, accentColor, accentOnColor) = if (active) {
        if (dark) {
            listOf(
                dev.kc4ca.doomshared.ui.StatusColors.darkGreen,
                dev.kc4ca.doomshared.ui.StatusColors.darkOnGreen,
                dev.kc4ca.doomshared.ui.StatusColors.darkGreenAccent,
                dev.kc4ca.doomshared.ui.StatusColors.onAccent,
            )
        } else {
            listOf(
                dev.kc4ca.doomshared.ui.StatusColors.lightGreen,
                dev.kc4ca.doomshared.ui.StatusColors.lightOnGreen,
                dev.kc4ca.doomshared.ui.StatusColors.lightGreenAccent,
                dev.kc4ca.doomshared.ui.StatusColors.onAccent,
            )
        }
    } else {
        if (dark) {
            listOf(
                dev.kc4ca.doomshared.ui.StatusColors.darkRed,
                dev.kc4ca.doomshared.ui.StatusColors.darkOnRed,
                dev.kc4ca.doomshared.ui.StatusColors.darkRedAccent,
                dev.kc4ca.doomshared.ui.StatusColors.onAccent,
            )
        } else {
            listOf(
                dev.kc4ca.doomshared.ui.StatusColors.lightRed,
                dev.kc4ca.doomshared.ui.StatusColors.lightOnRed,
                dev.kc4ca.doomshared.ui.StatusColors.lightRedAccent,
                dev.kc4ca.doomshared.ui.StatusColors.onAccent,
            )
        }
    }

    val title = when (health) {
        is ModeCoordinator.Health.Active -> when (mode) {
            CaptureMode.LSPOSED -> stringResource(R.string.status_active_title)
            CaptureMode.ROOT -> stringResource(R.string.status_root_active_title)
            CaptureMode.SHIZUKU -> stringResource(
                R.string.status_shizuku_active_title,
                health.detail ?: "ADB",
            )
        }
        is ModeCoordinator.Health.Pending -> when (health.reason) {
            ModeCoordinator.PendingReason.LSPOSED_NOT_HOOKED ->
                stringResource(R.string.status_pending_title)
            ModeCoordinator.PendingReason.ROOT_DENIED,
            ModeCoordinator.PendingReason.ROOT_CONNECTING,
            -> stringResource(R.string.status_root_pending_title)
            ModeCoordinator.PendingReason.SHIZUKU_NOT_INSTALLED ->
                stringResource(R.string.status_shizuku_not_installed_title)
            ModeCoordinator.PendingReason.SHIZUKU_NOT_RUNNING ->
                stringResource(R.string.status_shizuku_not_running_title)
            ModeCoordinator.PendingReason.SHIZUKU_PERMISSION_REQUIRED ->
                stringResource(R.string.status_shizuku_perm_title)
            ModeCoordinator.PendingReason.SHIZUKU_CONNECTING ->
                stringResource(R.string.status_shizuku_connecting_title)
        }
    }

    Surface(
        color = cardColor,
        contentColor = onCardColor,
        shape = RoundedCornerShape(28.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Box(
                    Modifier
                        .size(48.dp)
                        .background(
                            accentColor,
                            RoundedCornerShape(16.dp),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (active) Icons.Rounded.VerifiedUser else Icons.Rounded.ErrorOutline,
                        contentDescription = null,
                        tint = accentOnColor,
                    )
                }
                Column {
                    Text(
                        stringResource(
                            if (active) R.string.status_active_label
                            else R.string.status_pending_label
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = accentColor,
                    )
                    Text(
                        title,
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            }

            if (health is ModeCoordinator.Health.Pending) {
                when (health.reason) {
                    ModeCoordinator.PendingReason.LSPOSED_NOT_HOOKED -> {
                        Text(
                            stringResource(R.string.status_pending_text),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Chip(stringResource(R.string.settings_module_scope_hint_systemui))
                            Chip(stringResource(R.string.settings_module_scope_hint_intentresolver))
                        }
                        Button(onClick = onRestartSystemUi, enabled = !busy) {
                            Text(stringResource(R.string.settings_restart_systemui))
                        }
                    }
                    ModeCoordinator.PendingReason.ROOT_DENIED -> {
                        Text(
                            stringResource(R.string.status_root_denied_text),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    ModeCoordinator.PendingReason.ROOT_CONNECTING -> {
                        Text(
                            stringResource(R.string.status_root_connecting_text),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    ModeCoordinator.PendingReason.SHIZUKU_NOT_INSTALLED -> {
                        Text(
                            stringResource(R.string.status_shizuku_not_installed_text),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    ModeCoordinator.PendingReason.SHIZUKU_NOT_RUNNING -> {
                        Text(
                            stringResource(R.string.status_shizuku_not_running_text),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Button(onClick = onOpenShizuku) {
                            Text(stringResource(R.string.status_shizuku_open_btn))
                        }
                    }
                    ModeCoordinator.PendingReason.SHIZUKU_PERMISSION_REQUIRED -> {
                        Text(
                            stringResource(R.string.status_shizuku_perm_text),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Button(onClick = onGrantShizuku) {
                            Text(stringResource(R.string.status_shizuku_grant_btn))
                        }
                    }
                    ModeCoordinator.PendingReason.SHIZUKU_CONNECTING -> {
                        Text(
                            stringResource(R.string.status_shizuku_connecting_text),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Chip(text: String) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
        modifier = Modifier.height(32.dp),
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 12.dp)) {
            Text(text, style = MaterialTheme.typography.labelMedium)
        }
    }
}

// ------------------------------------------------------------ A4: grouped list

@Composable
fun Section(title: String, content: @Composable () -> Unit) {
    Column {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 32.dp, bottom = 8.dp),
        )
        content()
    }
}

/** Android-16-style grouped row: 24dp outer corners, 4dp inner, 2dp gaps, smoothly animated. */
@Composable
fun Item(
    icon: ImageVector,
    isGroupFirst: Boolean,
    isGroupLast: Boolean,
    modifier: Modifier = Modifier,
    iconError: Boolean = false,
    column: Boolean = false,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
    trail: (@Composable () -> Unit)? = null,
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {},
) {
    val topShape by animateDpAsState(
        targetValue = if (isGroupFirst) 24.dp else 4.dp,
        animationSpec = tween(220),
        label = "itemTopCorner",
    )
    val bottomShape by animateDpAsState(
        targetValue = if (isGroupLast) 24.dp else 4.dp,
        animationSpec = tween(220),
        label = "itemBottomCorner",
    )
    val shape = RoundedCornerShape(
        topStart = topShape, topEnd = topShape,
        bottomStart = bottomShape, bottomEnd = bottomShape,
    )
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = shape,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .then(if (isGroupFirst) Modifier else Modifier.padding(top = 2.dp))
            .clip(shape)
            .then(if (onClick != null && enabled) Modifier.clickable(onClick = onClick) else Modifier),
    ) {
        val contentAlpha = if (enabled) 1f else 0.45f
        if (column) {
            Column(Modifier.padding(16.dp).alpha(contentAlpha)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    LeadingIcon(icon, iconError)
                    // title/value head takes the remaining width
                    content()
                }
                // full-width body (slider / segmented group) BELOW the head
                trail?.invoke()
            }
        } else {
            Row(
                Modifier.padding(16.dp).alpha(contentAlpha),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                LeadingIcon(icon, iconError)
                content()
                trail?.invoke()
            }
        }
    }
}

@Composable
private fun LeadingIcon(icon: ImageVector, error: Boolean) {
    Box(
        Modifier
            .size(40.dp)
            .background(
                if (error) MaterialTheme.colorScheme.errorContainer
                else MaterialTheme.colorScheme.secondaryContainer,
                CircleShape,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = if (error) MaterialTheme.colorScheme.onErrorContainer
            else MaterialTheme.colorScheme.onSecondaryContainer,
        )
    }
}

// ------------------------------------------------------------ rows

@Composable
fun ToggleRow(
    icon: ImageVector,
    title: String,
    checked: Boolean,
    onChecked: (Boolean) -> Unit,
    isGroupFirst: Boolean,
    isGroupLast: Boolean,
    iconError: Boolean = false,
    enabled: Boolean = true,
    subtitle: String? = null,
) {
    Item(
        icon = icon,
        iconError = iconError,
        isGroupFirst = isGroupFirst,
        isGroupLast = isGroupLast,
        enabled = enabled,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onChecked,
            thumbContent = if (checked) {
                { Icon(Icons.Rounded.Check, null, Modifier.size(16.dp)) }
            } else null,
        )
    }
}

@Composable
fun SliderRow(
    ctx: android.content.Context,
    icon: ImageVector,
    title: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    step: Float,
    format: SliderFormats,
    isGroupFirst: Boolean,
    isGroupLast: Boolean,
    onChange: (Float) -> Unit,
) {
    Item(
        icon = icon,
        isGroupFirst = isGroupFirst,
        isGroupLast = isGroupLast,
        column = true,
        trail = {
            // Full-width continuous track below the title row (A6):
            // value snaps to `step` on change, steps=0 (no dots).
            Slider(
                value = value,
                onValueChange = { raw ->
                    val snapped = (raw / step).toInt() * step
                    onChange(snapped.coerceIn(range.start, range.endInclusive))
                },
                valueRange = range,
                steps = 0,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
            )
        },
    ) {
        // Head: icon + title + primary-colored value (weight in the head Row).
        Text(
            title,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.weight(1f),
        )
        Text(
            formatSlider(ctx, value, format),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

/** A6: copy-keep as a 4-option segmented choice group. */
@Composable
fun SegmentedItem(
    ctx: android.content.Context,
    icon: ImageVector,
    title: String,
    options: LongArray,
    selectedMs: Long,
    isGroupLast: Boolean = true,
    onSelect: (Long) -> Unit,
) {
    val lastIndex = options.size - 1
    Item(
        icon = icon,
        isGroupFirst = false,
        isGroupLast = isGroupLast,
        column = true,
        trail = {
            // The 4-option group fills the row width below the title (A6).
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                options.forEachIndexed { i, ms ->
                    val selected = ms == selectedMs
                    val shape = when {
                        options.size == 1 -> RoundedCornerShape(20.dp)
                        i == 0 -> RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp)
                        i == lastIndex -> RoundedCornerShape(topEnd = 20.dp, bottomEnd = 20.dp)
                        else -> RoundedCornerShape(8.dp)
                    }
                    Surface(
                        shape = shape,
                        color = if (selected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surfaceContainerHighest,
                        contentColor = if (selected) MaterialTheme.colorScheme.onPrimary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .weight(1f)
                            .clickable { onSelect(ms) },
                    ) {
                        Text(
                            copyKeepLabel(ctx, ms),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            modifier = Modifier.padding(vertical = 10.dp),
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        },
    ) {
        Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
    }
}

fun copyKeepLabel(ctx: android.content.Context, ms: Long): String = when {
    ms <= 0 -> ctx.getString(dev.kc4ca.doomshared.R.string.copy_keep_off)
    ms >= 60_000 -> ctx.getString(
        dev.kc4ca.doomshared.R.string.unit_minutes, (ms / 60_000).toInt(),
    )
    else -> ctx.getString(dev.kc4ca.doomshared.R.string.unit_seconds, (ms / 1000).toInt())
}

// ------------------------------------------------------------ A8 dialog

@Composable
fun AutoEnableDialog(text: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_auto_dialog_title)) },
        text = { Text(text) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.settings_auto_dialog_enable))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.settings_auto_dialog_cancel))
            }
        },
    )
}

@Composable
fun FullAutoRequireDialog(
    onConfirm: (screenshots: Boolean, recordings: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var pickShot by remember { mutableStateOf(false) }
    var pickVideo by remember { mutableStateOf(false) }
    val canConfirm = pickShot || pickVideo

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                Icons.Rounded.VisibilityOff,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
            )
        },
        title = { Text(stringResource(R.string.settings_full_auto_req_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    stringResource(R.string.settings_full_auto_req_text),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .clickable { pickShot = !pickShot },
                ) {
                    Row(
                        Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = pickShot, onCheckedChange = { pickShot = it })
                        Spacer(Modifier.width(4.dp))
                        Text(
                            stringResource(R.string.settings_full_auto_opt_shot),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                }
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .clickable { pickVideo = !pickVideo },
                ) {
                    Row(
                        Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = pickVideo, onCheckedChange = { pickVideo = it })
                        Spacer(Modifier.width(4.dp))
                        Text(
                            stringResource(R.string.settings_full_auto_opt_video),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(pickShot, pickVideo) },
                enabled = canConfirm,
            ) {
                Text(stringResource(R.string.settings_auto_dialog_enable))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.settings_auto_dialog_cancel))
            }
        },
    )
}

@Composable
fun ShizukuAdvancedSection(
    version: Int,
    relyOnShizuku: Boolean,
    hideNotifFallback: Boolean,
    onRelyChange: (Boolean) -> Unit,
    onHideNotifChange: (Boolean) -> Unit,
) {
    val ctx = LocalContext.current
    val channelMuted = remember(version, hideNotifFallback) {
        ModeCoordinator.isWatcherChannelMuted(ctx)
    }

    Section(stringResource(R.string.settings_shizuku_adv_section)) {
        ToggleRow(
            icon = Icons.Rounded.Bolt,
            title = stringResource(R.string.settings_shizuku_rely_title),
            subtitle = stringResource(R.string.settings_shizuku_rely_sub),
            checked = relyOnShizuku,
            enabled = !hideNotifFallback,
            onChecked = onRelyChange,
            isGroupFirst = true,
            isGroupLast = false,
        )
        ToggleRow(
            icon = Icons.Rounded.NotificationsOff,
            title = stringResource(R.string.settings_shizuku_hide_notif_title),
            subtitle = stringResource(
                if (hideNotifFallback && channelMuted) R.string.settings_shizuku_hide_notif_muted_sub
                else R.string.settings_shizuku_hide_notif_sub,
            ),
            checked = hideNotifFallback,
            enabled = !relyOnShizuku,
            onChecked = onHideNotifChange,
            isGroupFirst = false,
            isGroupLast = true,
        )
    }
}

// ------------------------------------------------------------ A9: permissions

private data class PermInfo(val title: String, val granted: Boolean, val request: () -> Unit)

@Composable
fun PermissionsSection(
    version: Int,
    localeKey: String,
    captureMode: CaptureMode,
    onPrivilegedMediaGrant: () -> Unit,
) {
    val ctx = LocalContext.current
    // version + localeKey re-read permission state & labels on ON_RESUME / language switch
    val perms = remember(version, captureMode, localeKey) {
        readPermissions(ctx, captureMode, onPrivilegedMediaGrant)
    }
    val allGranted = perms.all { it.granted }
    var expanded by remember { mutableStateOf(false) }

    Section(stringResource(R.string.settings_perm_section)) {
        if (!allGranted) expanded = true // missing permissions: group stays open

        if (allGranted) {
            Item(
                icon = Icons.Rounded.VerifiedUser,
                isGroupFirst = true,
                isGroupLast = !expanded,
                onClick = { expanded = !expanded },
            ) {
                Text(
                    stringResource(R.string.settings_perm_all_ok),
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f),
                )
                // Material chevron instead of a text glyph (owner: the \u25BC
                // character "looked bad and not native"); it also rotates
                // with the expansion below.
                Icon(
                    Icons.Rounded.KeyboardArrowDown,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.rotate(if (expanded) 180f else 0f),
                )
            }
        }
        // Smooth height transition (owner: the three permission rows
        // "popped in instantly" \u2014 animate the reveal/collapse instead).
        androidx.compose.animation.AnimatedVisibility(
            visible = !allGranted || expanded,
            enter = androidx.compose.animation.expandVertically(
                animationSpec = tween(220),
            ) + androidx.compose.animation.fadeIn(tween(220)),
            exit = androidx.compose.animation.shrinkVertically(
                animationSpec = tween(220),
            ) + androidx.compose.animation.fadeOut(tween(180)),
        ) {
            Column {
                perms.forEachIndexed { i, p ->
                    Item(
                        icon = if (p.granted) Icons.Rounded.Check else Icons.Rounded.ErrorOutline,
                        iconError = !p.granted,
                        isGroupFirst = allGranted.not() && i == 0,
                        isGroupLast = i == perms.lastIndex,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                p.title,
                                style = MaterialTheme.typography.bodyLarge,
                                color = if (p.granted) MaterialTheme.colorScheme.onSurface
                                else MaterialTheme.colorScheme.error,
                            )
                        }
                        if (!p.granted) {
                            TextButton(onClick = p.request) {
                                Text(stringResource(R.string.settings_perm_grant))
                            }
                        } else {
                            Icon(
                                Icons.Rounded.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun readPermissions(
    ctx: android.content.Context,
    captureMode: CaptureMode,
    onPrivilegedMediaGrant: () -> Unit,
): List<PermInfo> {
    val notifGranted = if (Build.VERSION.SDK_INT >= 33)
        ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    else true
    val mediaGranted = Build.VERSION.SDK_INT >= 30 &&
        android.provider.MediaStore.canManageMedia(ctx)
    return listOf(
        PermInfo(
            ctx.getString(R.string.settings_perm_overlay),
            android.provider.Settings.canDrawOverlays(ctx),
        ) {
            ctx.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${ctx.packageName}"),
                ),
            )
        },
        PermInfo(ctx.getString(R.string.settings_perm_notif), notifGranted) {
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.findActivity()?.requestPermissions(
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1,
                )
            }
        },
        PermInfo(ctx.getString(R.string.settings_perm_media), mediaGranted) {
            if (captureMode == CaptureMode.ROOT || captureMode == CaptureMode.SHIZUKU) {
                onPrivilegedMediaGrant()
            } else if (Build.VERSION.SDK_INT >= 30) {
                ctx.startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_MANAGE_MEDIA,
                        Uri.parse("package:${ctx.packageName}"),
                    ),
                )
            }
        },
    )
}

// ------------------------------------------------------------ restart (A2)

/**
 * Settings row that OPENS the dedicated log-manager page (owner request:
 * not a popup — a full activity) — shows the newest entry inline.
 */
@Composable
fun SettingsDebugLogs(version: Int) {
    val context = LocalContext.current
    val logs = remember(version) {
        runCatching { dev.kc4ca.doomshared.debug.DebugLog.savedLogs(context) }
            .getOrDefault(emptyList())
    }
    val loggingOn = remember(version) { Prefs.get(context).debugLoggingEnabled }

    Section(stringResource(R.string.settings_debug_section)) {
        Item(
            icon = Icons.Rounded.BugReport,
            isGroupFirst = true,
            isGroupLast = true,
            onClick = {
                context.startActivity(
                    android.content.Intent(context, DebugLogsActivity::class.java),
                )
            },
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.settings_debug_section),
                    style = MaterialTheme.typography.bodyLarge,
                )
                val statePrefix = stringResource(
                    if (loggingOn) R.string.debug_state_on else R.string.debug_state_off,
                )
                Text(
                    if (logs.isEmpty()) {
                        "$statePrefix · ${stringResource(R.string.settings_debug_none_yet)}"
                    } else {
                        "$statePrefix · " + stringResource(
                            R.string.settings_debug_entry_count,
                            logs.size,
                            logs.first().name.removePrefix("share-").removeSuffix(".log"),
                        )
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}


/**
 * SystemUI restart via the device su provider — result surfaces as a
 * Snackbar (A2), never a static line. Also kills the IntentResolver
 * process: it survives a SystemUI restart and would keep serving STALE
 * module classes from the pre-update APK (measured on-device: pid 3894
 * kept swapping with old claim modes after the app updated). The
 * resolver is demand-spawned, so the next share brings fresh classes.
 */
private fun restartSystemUi(
    ctx: android.content.Context,
    onResult: (busy: Boolean, message: String?) -> Unit,
) {
    onResult(true, null)
    Thread {
        val result = runCatching {
            android.util.Log.i(
                "Doomshared.Restart",
                "restart requested: killing systemui + intentresolver",
            )
            // Kill both processes pointed by one shell line; exit code comes
            // from the shell — a missing process is not an error for us.
            val p = ProcessBuilder(
                "su", "0", "sh", "-c",
                "killall com.android.systemui; killall com.android.intentresolver; true",
            )
                .redirectErrorStream(true)
                .start()
            val out = p.inputStream.bufferedReader().readText().trim()
            p.waitFor()
            android.util.Log.i(
                "Doomshared.Restart",
                "restart shell finished: exit=${p.exitValue()} out='$out'",
            )
            when {
                p.exitValue() == 0 -> ctx.getString(R.string.settings_restart_ok)
                else -> ctx.getString(
                    R.string.settings_restart_failed, out.ifEmpty { "exit=${p.exitValue()}" },
                )
            }
        }.getOrElse { t ->
            android.util.Log.w(
                "Doomshared.Restart",
                "restart failed: ${t.message}",
            )
            ctx.getString(R.string.settings_restart_failed, t.message ?: t.javaClass.simpleName)
        }
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            onResult(false, result)
        }
    }.start()
}
