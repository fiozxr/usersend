package dev.fiozxr.usersend.ui

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import dev.fiozxr.usersend.AppSettings
import dev.fiozxr.usersend.ReceivedEntry
import dev.fiozxr.usersend.ServerRuntime
import dev.fiozxr.usersend.UsersendApplication
import dev.fiozxr.usersend.net.LanIp
import dev.fiozxr.usersend.server.ReceiveProgress
import java.io.File

/**
 * Receive (home) tab: the animated paper-plane icon, device alias, LAN visual
 * IDs and the "Receive via link" button — plus History and Info corner actions.
 * The server itself starts automatically; there is no start/stop button here.
 */
@Composable
fun ReceiveTab(
    settings: AppSettings,
    onOpenLink: () -> Unit,
    onOpenHistory: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val app = context.applicationContext as UsersendApplication
    val state by ServerRuntime.state.collectAsState()
    val receives by app.incoming.activeReceives.collectAsState()
    var showInfo by rememberSaveable { mutableStateOf(false) }
    val ips = remember(state.running, state.ip, state.port) {
        LanIp.findAll().ifEmpty { listOfNotNull(state.ip) }
    }
    val displayName = if (state.running) state.deviceName.ifBlank { settings.alias } else settings.alias
    val nameSize = when {
        displayName.length <= 10 -> 48.sp
        displayName.length <= 16 -> 36.sp
        displayName.length <= 24 -> 28.sp
        else -> 22.sp
    }

    Box(modifier = modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 30.dp, vertical = 30.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                AnimatedHomeIcon(
                    modifier = Modifier.size(150.dp),
                    animated = settings.animations,
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    displayName,
                    fontSize = nameSize,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = when {
                        !state.running -> "Offline"
                        ips.isEmpty() -> "Unknown"
                        else -> visualIdLabel(ips)
                    },
                    fontSize = 24.sp,
                    textAlign = TextAlign.Center,
                    color = if (state.running) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (receives.isNotEmpty()) {
                ReceivingTransfersCard(
                    receives = receives,
                    onDismiss = { app.incoming.dismissProgress(it) },
                    modifier = Modifier.padding(bottom = 14.dp),
                )
            }
            OutlinedButton(onClick = onOpenLink) {
                Icon(Icons.Filled.Language, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Receive via link")
            }
            Spacer(Modifier.height(15.dp))
        }

        // Top-right corner actions (history hidden while the info card is open).
        Row(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(20.dp),
        ) {
            if (!showInfo) {
                IconButton(onClick = onOpenHistory) {
                    Icon(Icons.Filled.History, contentDescription = "History")
                }
            }
            IconButton(onClick = { showInfo = !showInfo }) {
                Icon(Icons.Filled.Info, contentDescription = "Info")
            }
        }

        if (showInfo) {
            Card(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 72.dp, end = 15.dp)
                    .widthIn(max = 300.dp),
            ) {
                Column(
                    modifier = Modifier.padding(15.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    InfoRow("Device name", displayName)
                    InfoRow("IP", if (ips.isEmpty()) "Unknown" else ips.joinToString("\n"))
                    InfoRow("Port", if (state.running) state.port.toString() else "-")
                    state.error?.let {
                        Text(
                            it,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    }
}

/** Live progress of app-to-app receives (accepted transfers), above the link button. */
@Composable
private fun ReceivingTransfersCard(
    receives: List<ReceiveProgress>,
    onDismiss: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            receives.forEach { r ->
                val accent = when {
                    r.failed -> MaterialTheme.colorScheme.error
                    r.done -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.primary
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        when {
                            r.failed -> Icons.Filled.Error
                            r.done -> Icons.Filled.CheckCircle
                            else -> Icons.Filled.History
                        },
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.size(22.dp),
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            when {
                                r.failed -> "Receive failed"
                                r.done -> "Received ${r.saved.size} file(s)"
                                else -> "Receiving from ${r.sender.alias}"
                            },
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            "${r.saved.size}/${r.filesTotal} files · " +
                                "${formatBytes(r.bytesReceived)} of ${formatBytes(r.bytesTotal)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (r.done) {
                        IconButton(onClick = { onDismiss(r.sessionId) }) {
                            Icon(Icons.Filled.Close, contentDescription = "Dismiss")
                        }
                    }
                }
                if (!r.done) {
                    LinearProgressIndicator(
                        progress = { r.fraction },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (r.currentFile.isNotBlank()) {
                        Text(
                            "Receiving ${r.currentFile}…",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else if (r.saved.isNotEmpty()) {
                    Text(
                        r.saved.joinToString(", "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(label, modifier = Modifier.width(104.dp))
        Text(value, modifier = Modifier.weight(1f))
    }
}

/** Receive history: files uploaded from browsers (newest first). */
@Composable
fun HistoryDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as UsersendApplication
    val entries by app.history.state.collectAsState()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("History") },
        text = {
            if (entries.isEmpty()) {
                Text("The history is empty.")
            } else {
                LazyColumn(
                    modifier = Modifier.heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(entries, key = { it.id }) { entry ->
                        HistoryRow(entry) { app.history.remove(entry.id) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
        dismissButton = {
            if (entries.isNotEmpty()) {
                TextButton(onClick = { app.history.clear() }) { Text("Delete history") }
            }
        },
    )
}

@Composable
private fun HistoryRow(entry: ReceivedEntry, onRemove: () -> Unit) {
    val context = LocalContext.current
    val file = remember(entry.path) {
        entry.path.takeIf { it.isNotBlank() }?.let { File(it) }
    }
    val canShare = file != null && file.isFile
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                entry.name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                fontWeight = FontWeight.Medium,
            )
            Text(
                buildString {
                    append(formatBytes(entry.size))
                    append(" · ")
                    append(formatTimestamp(entry.at))
                    if (entry.source.isNotBlank()) {
                        append(" · ")
                        append(entry.source)
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (canShare) {
            IconButton(onClick = {
                val f = file ?: return@IconButton
                runCatching {
                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
                    val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = mime
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(intent, "Share file"))
                }.onFailure {
                    Toast.makeText(context, "File is no longer available", Toast.LENGTH_SHORT).show()
                }
            }) {
                Icon(Icons.Filled.Share, contentDescription = "Share file")
            }
        }
        IconButton(onClick = onRemove) {
            Icon(Icons.Filled.Close, contentDescription = "Remove from history")
        }
    }
}
