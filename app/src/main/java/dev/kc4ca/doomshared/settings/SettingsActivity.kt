package dev.kc4ca.doomshared.settings

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.material3.Surface
import androidx.compose.material3.MaterialTheme as MT
import dev.kc4ca.doomshared.R
import dev.kc4ca.doomshared.bubble.BubbleController

class SettingsActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestEssentialPermissionsIfNeeded()
        setContent { SettingsScreen() }
    }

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

@Composable
fun SettingsScreen() {
    val ctx = LocalContext.current
    val prefs = remember { Prefs.get(ctx) }

    var bubbleMode by remember { mutableStateOf(prefs.bubbleManualMode) }
    var autoScreens by remember { mutableStateOf(prefs.autoScreenshots) }
    var autoVideo by remember { mutableStateOf(prefs.autoRecordings) }
    var holdMs by remember { mutableStateOf(prefs.holdThresholdMs.toFloat()) }
    var bubbleTimeout by remember { mutableStateOf(prefs.bubbleTimeoutMs.toFloat()) }
    var copyKeep by remember { mutableStateOf(prefs.copyKeepMs.toFloat()) }

    var overlayGranted by remember { mutableStateOf(BubbleController.canDrawOverlays(ctx)) }
    var notifGranted by remember {
        mutableStateOf(
            if (Build.VERSION.SDK_INT >= 33)
                ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
            else true,
        )
    }

    Surface(color = MT.colorScheme.background) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                stringResource(R.string.settings_title),
                style = MT.typography.headlineMedium,
            )
            Text(
                stringResource(R.string.settings_subtitle),
                style = MT.typography.bodyMedium,
                color = Color.Gray,
            )

            // Contract text — required disclosure
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MT.colorScheme.secondaryContainer,
                ),
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Default.Info, contentDescription = null)
                    Spacer(Modifier.width(10.dp))
                    Text(
                        stringResource(R.string.settings_contract),
                        style = MT.typography.bodySmall,
                    )
                }
            }

            Section(stringResource(R.string.settings_manuel_section)) {
                ToggleRow(
                    title = stringResource(R.string.settings_enable_bubble),
                    subtitle = stringResource(R.string.settings_enable_bubble_sub),
                    checked = bubbleMode,
                ) { v ->
                    bubbleMode = v
                    prefs.bubbleManualMode = v
                }
            }

            Section(stringResource(R.string.settings_timing_section)) {
                SliderRow(
                    title = stringResource(R.string.settings_hold_threshold),
                    valueMs = holdMs,
                    rangeMs = 250f..1500f,
                    stepMs = 50f,
                ) { v ->
                    holdMs = v
                    prefs.holdThresholdMs = v.toLong()
                }
                SliderRow(
                    title = stringResource(R.string.settings_bubble_timeout),
                    valueMs = bubbleTimeout,
                    rangeMs = 5_000f..30_000f,
                    stepMs = 1_000f,
                ) { v ->
                    bubbleTimeout = v
                    prefs.bubbleTimeoutMs = v.toLong()
                }
                SliderRow(
                    title = stringResource(R.string.settings_copy_keep),
                    valueMs = copyKeep,
                    rangeMs = 15_000f..300_000f,
                    stepMs = 15_000f,
                ) { v ->
                    copyKeep = v
                    prefs.copyKeepMs = v.toLong()
                }
            }

            Section(stringResource(R.string.settings_auto_section)) {
                ToggleRow(
                    title = stringResource(R.string.settings_auto_screenshot),
                    subtitle = stringResource(R.string.settings_auto_screenshot_sub),
                    checked = autoScreens,
                ) { v ->
                    autoScreens = v
                    prefs.autoScreenshots = v
                }
                ToggleRow(
                    title = stringResource(R.string.settings_auto_video),
                    subtitle = stringResource(R.string.settings_auto_video_sub),
                    checked = autoVideo,
                ) { v ->
                    autoVideo = v
                    prefs.autoRecordings = v
                }
            }

            Section(stringResource(R.string.settings_perm_section)) {
                PermissionRow(
                    title = stringResource(R.string.settings_perm_overlay),
                    subtitle = when {
                        overlayGranted -> stringResource(R.string.settings_perm_granted)
                        else -> stringResource(R.string.settings_perm_missing)
                    },
                    granted = overlayGranted,
                ) {
                    ctx.startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${ctx.packageName}"),
                        ),
                    )
                }
                PermissionRow(
                    title = stringResource(R.string.settings_perm_notif),
                    subtitle = when {
                        notifGranted -> stringResource(R.string.settings_perm_granted)
                        else -> stringResource(R.string.settings_perm_missing)
                    },
                    granted = notifGranted,
                ) {
                    if (Build.VERSION.SDK_INT >= 33) {
                        (ctx as? Activity)?.requestPermissions(
                            arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1,
                        )
                    }
                }
                PermissionRow(
                    title = stringResource(R.string.settings_perm_media),
                    subtitle = when {
                        Build.VERSION.SDK_INT >= 30 && android.provider.MediaStore.canManageMedia(ctx) ->
                            stringResource(R.string.settings_perm_granted)
                        else -> stringResource(R.string.settings_perm_missing)
                    },
                    granted = Build.VERSION.SDK_INT >= 30 &&
                        android.provider.MediaStore.canManageMedia(ctx),
                ) {
                    if (Build.VERSION.SDK_INT >= 30) {
                        ctx.startActivity(
                            Intent(
                                android.provider.Settings.ACTION_REQUEST_MANAGE_MEDIA,
                                Uri.parse("package:${ctx.packageName}"),
                            ),
                        )
                    }
                }
            }

            Section(stringResource(R.string.settings_diagnostics)) {
                Text(
                    stringResource(R.string.settings_hook_active,
                        if (prefs.hookActive) stringResource(R.string.settings_hook_active_yes)
                        else stringResource(R.string.settings_hook_active_no)),
                    style = MT.typography.bodySmall,
                )
                Text(
                    stringResource(R.string.settings_module_scope),
                    style = MT.typography.bodySmall,
                    color = Color.Gray,
                )
            }
        }
    }
}

@Composable
fun Section(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MT.typography.titleMedium)
        Card { Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) { content() } }
    }
}

@Composable
fun ToggleRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MT.typography.bodyLarge)
            Text(subtitle, style = MT.typography.bodySmall, color = Color.Gray)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/** Timing slider row: label + live ms readout + Slider. */
@Composable
fun SliderRow(
    title: String,
    valueMs: Float,
    rangeMs: ClosedFloatingPointRange<Float>,
    stepMs: Float,
    onChange: (Float) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MT.typography.bodyLarge, modifier = Modifier.weight(1f))
            Text(
                formatMs(valueMs),
                style = MT.typography.bodySmall,
                color = Color.Gray,
            )
        }
        Slider(
            value = valueMs,
            onValueChange = onChange,
            valueRange = rangeMs,
            steps = ((rangeMs.endInclusive - rangeMs.start) / stepMs).toInt() - 1,
        )
    }
}

private fun formatMs(ms: Float): String = when {
    ms >= 60_000f -> String.format("%.1f dk", ms / 60_000f)
    ms >= 1_000f -> String.format("%.1f sn", ms / 1_000f)
    else -> "${ms.toInt()} ms"
}

@Composable
fun PermissionRow(title: String, subtitle: String, granted: Boolean, onRequest: () -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MT.typography.bodyLarge)
            Text(subtitle, style = MT.typography.bodySmall, color = if (granted) Color(0xFF2E7D32) else Color(0xFFC62828))
        }
        if (!granted) {
            TextButton(onClick = onRequest) { Text("İzin ver") }
        }
    }
}
