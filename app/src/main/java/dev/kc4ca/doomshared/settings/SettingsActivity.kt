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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FormatSize
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SettingsApplications
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Timelapse
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.ZoomOutMap
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.layout

import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.kc4ca.doomshared.R
import dev.kc4ca.doomshared.bubble.HoldPanelView
import kotlinx.coroutines.launch

class SettingsActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestEssentialPermissionsIfNeeded()
        setContent { DoomsharedTheme { SettingsScreen() } }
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
            add(Manifest.permission.READ_MEDIA_IMAGES)
            add(Manifest.permission.READ_MEDIA_VIDEO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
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
// Live-hook trust window. History: 24h PROVED dishonest in the owner's
// revocation test — a disabled module left the card green for a day. But 10
// minutes PROVED too strict in daily use: the owner resized the bubble in
// settings, and with the last share older than 10 minutes the card read
// "hook not connected" while the hook was live — the demo overlay does NOT
// mint a new heartbeat (only a real module event does). 30 minutes keeps
// the revocation test meaningful (Vector off + half an hour → red) without
// false alarms inside one interactive sitting.
private const val HOOK_LIVE_WINDOW_MS = 30L * 60 * 1000

/**
 * Restart probe window (owner's LSPosed revocation test): the module pings
 * within seconds of its hooks landing after a SystemUI restart. If no fresh
 * heartbeat arrives within this window, the hook is NOT live — the card
 * settles red right there instead of after a 24h staleness wait.
 */
private const val PROBE_WINDOW_MS = 12_000L

/** One-time migration: snap a legacy slider value to the nearest option. */
fun snapCopyKeep(ms: Long): Long =
    COPY_KEEP_OPTIONS.minBy { kotlin.math.abs(it - ms) }

/** Value formats on slider rows. */
enum class SliderFormats { MS, SECONDS, PERCENT }

/**
 * Heartbeat age as a compact human string (for the revocation-test line).
 * Locale-aware units (owner caught "15 dk" on the English locale: the ages
 * were hard-coded Turkish). English users now see "15 min", Turkish "15 dk".
 */
fun formatHeartbeatAge(ctx: android.content.Context, ms: Long): String {
    val en = ctx.resources.configuration.locales[0].language == "en"
    fun unit(min: String, hour: String) = if (en) min to hour else "dk" to "sa"
    val (minUnit, hourUnit) = unit("min", "h")
    val minutes = ms / 60_000
    return when {
        minutes < 1 -> if (en) "<1 min" else "<1 dk"
        minutes < 60 -> "$minutes $minUnit"
        else -> {
            val h = minutes / 60
            val m = minutes % 60
            if (m == 0L) "$h $hourUnit" else "$h $hourUnit $m $minUnit"
        }
    }
}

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
fun SettingsScreen() {
    val ctx = LocalContext.current
    val prefs = remember { Prefs.get(ctx) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(
        androidx.compose.material3.rememberTopAppBarState(),
    )

    // ---------------------------------------------------- state
    var bubbleMode by remember { mutableStateOf(prefs.bubbleManualMode) }
    var autoScreens by remember { mutableStateOf(prefs.autoScreenshots) }
    var autoVideo by remember { mutableStateOf(prefs.autoRecordings) }
    var holdMs by remember { mutableStateOf(prefs.holdThresholdMs.toFloat()) }
    var bubbleTimeout by remember { mutableStateOf(prefs.bubbleTimeoutMs.toFloat()) }
    var panelScale by remember { mutableStateOf(prefs.panelScalePercent) }
    var iconScale by remember { mutableStateOf(prefs.iconScalePercent) }
    var copyKeepMs by remember { mutableStateOf(snapCopyKeep(prefs.copyKeepMs)) }

    // Restart via menu or status card
    var restartBusy by remember { mutableStateOf(false) }

    // Auto-enable confirm dialogs (A8)
    var pendingAutoShot by remember { mutableStateOf(false) }
    var pendingAutoVideo by remember { mutableStateOf(false) }

    // Permissions re-read on every ON_RESUME (A9); hook status re-reads with it
    var uiVersion by remember { mutableStateOf(0) }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) uiVersion++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    /** Restart probe state: 0 = idle; otherwise the probe window [since, until]. */
    var probeWindowSinceMs by remember { mutableStateOf(0L) }
    var probeWindowUntilMs by remember { mutableStateOf(0L) }
    val probeTicker = remember { mutableStateOf(0L) }

    fun startRestartProbe() {
        probeWindowSinceMs = System.currentTimeMillis()
        probeWindowUntilMs = probeWindowSinceMs + PROBE_WINDOW_MS
        probeTicker.value = probeWindowUntilMs // trigger recomposition loop
        // Poll every ~3s: refresh the card as the fresh heartbeat lands or
        // the window expires (12s) and the verdict settles red.
        scope.launch {
            while (System.currentTimeMillis() < probeWindowUntilMs) {
                kotlinx.coroutines.delay(3000)
                probeTicker.value = System.currentTimeMillis()
            }
            probeTicker.value = System.currentTimeMillis() // final settle
        }
    }

    // Hook state fresh-read per uiVersion (A2): a module share-event within
    // the last 10 minutes proves the hook is live (Vector 2.2's read-only
    // remote-prefs mean the module itself cannot write the heartbeat; the
    // app records it when the module's event arrives).
    val hookActive = if (probeWindowUntilMs > 0L) {
        // RESTART PROBE (owner's LSPosed-revocation test): right after a
        // restart, liveness = a FRESH heartbeat within the probe window —
        // the module pings within seconds of its hooks landing. Without
        // permission no ping can arrive, so the card flips red in ~12s
        // instead of waiting 24h for the old heartbeat to go stale.
        prefs.lastHookHeartbeat >= probeWindowSinceMs
    } else {
        // Owner's revocation test PROVED the 24h staleness window is a lie:
        // with Vector fully disabled, an 18-minute-old heartbeat still read
        // "hook running" on a fresh app open. While hooked, the module
        // re-proves itself at every injection (SystemUI boot/restart,
        // resolver spawn) — within seconds. A heartbeat older than the live
        // window means NO new injection has happened since: red, honestly.
        remember(uiVersion, probeTicker.value) {
            prefs.hookActive &&
                System.currentTimeMillis() - prefs.lastHookHeartbeat < HOOK_LIVE_WINDOW_MS
        }
    }

    // Owner's planned LSPosed-revocation test: how long ago the module last
    // proved itself alive. While hooked, this barely moves; after the owner
    // pulls Vector's permission, it visibly climbs minute by minute — the
    // card becomes a live countdown instead of a 24h-delayed flip to red.
    val heartbeatAgeMs = remember(uiVersion) {
        if (prefs.lastHookHeartbeat == 0L) -1L
        else System.currentTimeMillis() - prefs.lastHookHeartbeat
    }

    fun showSnack(msg: String) {
        scope.launch { snackbar.showSnackbar(msg) }
    }

    /** Show the confirmation dialog instead of restarting directly. */
    var showRestartDialog by remember { mutableStateOf(false) }

    fun restart() {
        showRestartDialog = false
        // Owner-requested: restart attempts get their own debug-log window —
        // the restart→ping race (probe sometimes misses the fresh heartbeat)
        // becomes inspectable after the fact, like share sessions are.
        dev.kc4ca.doomshared.debug.DebugLog.beginSession(
            ctx,
            "restart-" + System.currentTimeMillis(),
        )
        restartSystemUi(ctx) { busy, msg ->
            restartBusy = busy
            msg?.let { showSnack(it) }
            if (!busy) {
                uiVersion++ // re-read hook status after the restart
                startRestartProbe() // owner's revocation test: 12s live verdict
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
                    // Owner (revocation-test era): the icon asks FIRST — an
                    // accidental tap must never restart SystemUI. The icon is
                    // the more elegant Refresh (two smooth arcs) — the old
                    // RestartAlt's asymmetric arrowhead "looked funny".
                    IconButton(onClick = { showRestartDialog = true }, enabled = !restartBusy) {
                        Icon(
                            Icons.Rounded.Refresh,
                            contentDescription = stringResource(
                                R.string.settings_restart_systemui,
                            ),
                        )
                    }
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

            HookStatusCard(
                active = hookActive,
                heartbeatAgeMs = heartbeatAgeMs,
                busy = restartBusy,
                onRestart = { restart() },
            )

            Section(stringResource(R.string.settings_manuel_section)) {
                ToggleRow(
                    icon = Icons.Rounded.TouchApp,
                    title = stringResource(R.string.settings_enable_bubble),
                    subtitle = stringResource(R.string.settings_enable_bubble_sub),
                    checked = bubbleMode,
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
                        }
                    },
                    isGroupFirst = false,
                    isGroupLast = false,
                )
                // Owner request: copy-keep lives UNDER auto mode where it
                // belongs mentally — it is the receiver's safety window.
                SegmentedItem(
                    ctx,
                    icon = Icons.Rounded.HourglassTop,
                    title = stringResource(R.string.settings_copy_keep),
                    options = COPY_KEEP_OPTIONS,
                    selectedMs = copyKeepMs,
                    onSelect = { ms ->
                        copyKeepMs = ms
                        prefs.copyKeepMs = ms
                    },
                )
            }

            PermissionsSection(version = uiVersion)

            SettingsDebugLogs(version = uiVersion)

            Spacer(Modifier.size(24.dp))
        }
    }

    // First-run onboarding (owner request): check LSPosed (module live?)
    // on first launch; once the hook is live, check ROOT access before the
    // user ever needs the restart button — a missing root shows a one-tap
    // notice instead of a silent failure later.
    var showOnboarding by remember { mutableStateOf(false) }
    var rootMissing by remember { mutableStateOf(false) }
    LaunchedEffect(uiVersion) {
        val prefsNow = Prefs.get(ctx)
        if (!firstRunShown && !prefsNow.hookActive) {
            firstRunShown = true
            showOnboarding = true // LSPosed kontrolü: modül henüz canlı değil
        } else if (!firstRunShown && prefsNow.hookActive) {
            firstRunShown = true
            if (!(ctx as? SettingsActivity)?.hasRootAccess()!!) rootMissing = true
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
}

// ------------------------------------------------------------ A2: status card

@Composable
fun HookStatusCard(
    active: Boolean,
    heartbeatAgeMs: Long = -1L,
    busy: Boolean,
    onRestart: () -> Unit,
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    // Owner request: active = SUCCESS GREEN (not the monet primary), pending
    // = alert red — tuned pairs for BOTH light and dark adaptive themes
    // (M3-style container tones; light uses muted sage不通, dark uses deep
    // green with high-contrast mint content so it reads "on" in the dark).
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
                        stringResource(
                            if (active) R.string.status_active_title
                            else R.string.status_pending_title
                        ),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            }

            if (!active) {
                Text(
                    stringResource(R.string.status_pending_text),
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Chip(stringResource(R.string.settings_module_scope_hint_systemui))
                    Chip(stringResource(R.string.settings_module_scope_hint_intentresolver))
                }
                Button(onClick = onRestart, enabled = !busy) {
                    Text(stringResource(R.string.settings_restart_systemui))
                }
            } else {
                // Heartbeat age line (owner's revocation test): tiny, muted —
                // just enough to SEE the module's last proof of life age in
                // real time while permission is being pulled in Vector.
                if (heartbeatAgeMs >= 0) {
                    Text(
                        stringResource(
                            R.string.status_heartbeat_age,
                            formatHeartbeatAge(ctx, heartbeatAgeMs),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                // Owner: no restart button in the green card — the top-bar
                // Refresh icon (with its confirm dialog) already owns that.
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

/** Android-16-style grouped row: 24dp outer corners, 4dp inner, 2dp gaps. */
@Composable
fun Item(
    icon: ImageVector,
    isGroupFirst: Boolean,
    isGroupLast: Boolean,
    modifier: Modifier = Modifier,
    iconError: Boolean = false,
    column: Boolean = false,
    onClick: (() -> Unit)? = null,
    trail: (@Composable () -> Unit)? = null,
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {},
) {
    val topShape = if (isGroupFirst) 24.dp else 4.dp
    val bottomShape = if (isGroupLast) 24.dp else 4.dp
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(topStart = topShape, topEnd = topShape,
            bottomStart = bottomShape, bottomEnd = bottomShape),
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .then(if (isGroupFirst) Modifier else Modifier.padding(top = 2.dp))
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
    ) {
        if (column) {
            Column(Modifier.padding(16.dp)) {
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
                Modifier.padding(16.dp),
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
    subtitle: String? = null,
) {
    Item(icon = icon, iconError = iconError, isGroupFirst = isGroupFirst,
        isGroupLast = isGroupLast) {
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
    onSelect: (Long) -> Unit,
) {
    val lastIndex = options.size - 1
    Item(
        icon = icon,
        isGroupFirst = false,
        isGroupLast = true,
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

// ------------------------------------------------------------ A9: permissions

private data class PermInfo(val title: String, val granted: Boolean, val request: () -> Unit)

@Composable
fun PermissionsSection(version: Int) {
    val ctx = LocalContext.current
    // version forces a re-read after every ON_RESUME (A9)
    val perms = remember(version) { readPermissions(ctx) }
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
                Text(
                    if (expanded) "\u25B2" else "\u25BC",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (!allGranted || expanded) {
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
        if (allGranted && expanded) {
            // collapse affordance: tap the header again
        }
    }
}

private fun readPermissions(ctx: android.content.Context): List<PermInfo> {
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
                (ctx as? Activity)?.requestPermissions(
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1,
                )
            }
        },
        PermInfo(ctx.getString(R.string.settings_perm_media), mediaGranted) {
            if (Build.VERSION.SDK_INT >= 30) {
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

    // Always visible (owner could not find it when empty): the row opens
    // the page even with zero logs — the page explains the capture flow.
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
                Text(
                    if (logs.isEmpty()) {
                        stringResource(R.string.settings_debug_none_yet)
                    } else {
                        stringResource(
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
