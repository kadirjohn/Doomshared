package dev.kc4ca.doomshared.settings

import android.content.Intent
import android.net.Uri
import android.os.Bundle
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Deselect
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.Share
import androidx.compose.ui.draw.clip
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import dev.kc4ca.doomshared.R
import dev.kc4ca.doomshared.debug.DebugLog
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Owner-requested debug log manager (settings → Debug): a full PAGE — not a
 * popup — showing every capture-window log recorded by the app. The user
 * selects entries and shares them individually or zipped together, or
 * deletes them.
 */
class DebugLogsActivity : ComponentActivity() {

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { DoomsharedTheme { DebugLogsScreen() } }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DebugLogsScreen() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    var logs by remember { mutableStateOf(DebugLog.savedLogs(ctx)) }
    val selected = remember { mutableStateOf(setOf<File>()) }
    val prefs = remember { Prefs.get(ctx) }
    var loggingEnabled by remember { mutableStateOf(prefs.debugLoggingEnabled) }
    var maxFiles by remember { mutableStateOf(prefs.debugMaxFiles) }

    fun refresh() {
        logs = DebugLog.savedLogs(ctx)
        selected.value = selected.value.filter { it.exists() }.toSet()
    }

    fun updateMaxFiles(next: Int) {
        maxFiles = next
        prefs.debugMaxFiles = next
        DebugLog.pruneToLimit(ctx, next)
        refresh()
    }

    fun shareOne(f: File) {
        val ok = DebugLog.shareFile(ctx, f)
        if (!ok) scope.launch {
            snackbar.showSnackbar(ctx.getString(R.string.debug_share_failed))
        }
    }

    fun shareZip() {
        val picked = selected.value
        if (picked.isEmpty()) return
        scope.launch {
            snackbar.showSnackbar(ctx.getString(R.string.debug_zipping))
        }
        Thread {
            val zip = DebugLog.zipSelected(ctx, picked.toList())
            val ok = zip != null && DebugLog.shareFile(ctx, zip!!, "application/zip")
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                scope.launch {
                    snackbar.showSnackbar(
                        if (ok) ctx.getString(R.string.debug_zip_ready)
                        else ctx.getString(R.string.debug_share_failed),
                    )
                }
            }
        }.apply { isDaemon = true }.start()
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            LargeTopAppBar(
                title = { Text(stringResource(R.string.debug_page_title)) },
                colors = TopAppBarDefaults.largeTopAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
                navigationIcon = {
                    IconButton(onClick = { (ctx as? ComponentActivity)?.finish() }) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null)
                    }
                },
                actions = {
                    val allSelected = logs.isNotEmpty() && selected.value.size == logs.size
                    if (logs.isNotEmpty()) {
                        IconButton(
                            onClick = {
                                selected.value = if (allSelected) emptySet() else logs.toSet()
                            },
                        ) {
                            Icon(
                                if (allSelected) Icons.Rounded.Deselect else Icons.Rounded.SelectAll,
                                contentDescription = stringResource(
                                    if (allSelected) R.string.debug_deselect_all
                                    else R.string.debug_select_all,
                                ),
                            )
                        }
                    }
                    TextButton(
                        onClick = { shareZip() },
                        enabled = selected.value.isNotEmpty(),
                    ) {
                        Icon(Icons.Rounded.Share, contentDescription = null)
                        Spacer(Modifier.size(6.dp))
                        Text(stringResource(R.string.debug_zip_share))
                    }
                    IconButton(
                        onClick = {
                            selected.value.forEach { it.delete() }
                            refresh()
                        },
                        enabled = selected.value.isNotEmpty(),
                    ) {
                        Icon(Icons.Rounded.Delete, contentDescription = null)
                    }
                },
            )
        },
    ) { inner ->
        Column(Modifier.fillMaxSize().padding(inner)) {
            Column(Modifier.padding(top = 8.dp, bottom = 12.dp)) {
                ToggleRow(
                    icon = Icons.Rounded.BugReport,
                    title = stringResource(R.string.debug_enable_logging_title),
                    subtitle = stringResource(R.string.debug_enable_logging_sub),
                    checked = loggingEnabled,
                    onChecked = { v ->
                        loggingEnabled = v
                        prefs.debugLoggingEnabled = v
                    },
                    isGroupFirst = true,
                    isGroupLast = false,
                )
                MaxFilesCard(
                    selected = maxFiles,
                    onSelect = { updateMaxFiles(it) },
                )
            }

            if (logs.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            Icons.Rounded.BugReport,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(48.dp),
                        )
                        Spacer(Modifier.size(12.dp))
                        Text(
                            stringResource(R.string.debug_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 32.dp),
                        )
                    }
                }
                return@Column
            }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                val lastIdx = logs.lastIndex
                itemsIndexed(logs) { index, f ->
                    val isSelected = f in selected.value
                    LogRow(
                        file = f,
                        selected = isSelected,
                        isFirst = index == 0,
                        isLast = index == lastIdx,
                        onClick = {
                            selected.value =
                                if (isSelected) selected.value - f
                                else selected.value + f
                        },
                        onShare = { shareOne(f) },
                    )
                }
                item { Spacer(Modifier.size(24.dp)) }
            }
        }
    }
}

@Composable
private fun MaxFilesCard(
    selected: Int,
    onSelect: (Int) -> Unit,
) {
    val options = DebugLog.MAX_FILES_OPTIONS
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(
            topStart = 4.dp, topEnd = 4.dp,
            bottomStart = 24.dp, bottomEnd = 24.dp,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(top = 2.dp),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(
                stringResource(R.string.debug_max_files_title),
                style = MaterialTheme.typography.bodyLarge,
            )
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                options.forEachIndexed { i, count ->
                    val isSelected = count == selected
                    val shape = when (i) {
                        0 -> RoundedCornerShape(
                            topStart = 20.dp, bottomStart = 20.dp,
                            topEnd = 8.dp, bottomEnd = 8.dp,
                        )
                        options.lastIndex -> RoundedCornerShape(
                            topStart = 8.dp, bottomStart = 8.dp,
                            topEnd = 20.dp, bottomEnd = 20.dp,
                        )
                        else -> RoundedCornerShape(8.dp)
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
                            .clickable { onSelect(count) },
                    ) {
                        Text(
                            count.toString(),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            modifier = Modifier.padding(vertical = 10.dp),
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LogRow(
    file: File,
    selected: Boolean,
    isFirst: Boolean,
    isLast: Boolean,
    onClick: () -> Unit,
    onShare: () -> Unit,
) {
    val top = if (isFirst) 24.dp else 4.dp
    val bottom = if (isLast) 24.dp else 4.dp
    val shape = RoundedCornerShape(
        topStart = top, topEnd = top,
        bottomStart = bottom, bottomEnd = bottom,
    )
    Surface(
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer
        else MaterialTheme.colorScheme.surfaceContainer,
        shape = shape,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(shape),
    ) {
        Row(
            Modifier
                .clickable(onClick = onClick)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            LeadingCircle(Icons.Rounded.BugReport)
            Column(Modifier.weight(1f)) {
                Text(
                    file.name.removePrefix("share-").removeSuffix(".log"),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                )
                Text(
                    "${(file.length() / 1024).coerceAtLeast(1)} KB · " +
                        SimpleDateFormat("dd.MM HH:mm", Locale.getDefault())
                            .format(Date(file.lastModified())),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Checkbox(checked = selected, onCheckedChange = { onClick() })
            IconButton(onClick = onShare) {
                Icon(
                    Icons.Rounded.Share,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun LeadingCircle(icon: ImageVector) {
    Box(
        Modifier
            .size(40.dp)
            .background(MaterialTheme.colorScheme.secondaryContainer, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSecondaryContainer,
        )
    }
}
