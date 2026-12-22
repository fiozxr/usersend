package dev.fiozxr.usersend.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AdsClick
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.HelpOutline
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Subject
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.fiozxr.usersend.AppSettings
import dev.fiozxr.usersend.ServerRuntime
import dev.fiozxr.usersend.UsersendApplication
import dev.fiozxr.usersend.net.LanIdentity
import dev.fiozxr.usersend.net.LanSendResult
import dev.fiozxr.usersend.net.LanSender
import dev.fiozxr.usersend.net.LanTarget
import dev.fiozxr.usersend.net.lanAppVersion
import dev.fiozxr.usersend.net.lanDeviceModel
import dev.fiozxr.usersend.nsd.NsdDiscovery
import dev.fiozxr.usersend.server.SharedItem
import dev.fiozxr.usersend.util.TreeWalker
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class OutgoingFileState { Pending, Sending, Done, Failed }

private data class OutgoingFile(
    val name: String,
    val size: Long,
    val state: OutgoingFileState = OutgoingFileState.Pending,
    val sent: Long = 0,
)

private data class SendOutcome(val text: String, val ok: Boolean)

private data class SendProgress(
    val targetName: String = "",
    val targetModel: String = "",
    val targetIndex: Int = 0,
    val targetCount: Int = 1,
    val sentBytes: Long = 0,
    val totalBytes: Long = 0,
    val filesDone: Int = 0,
    val filesTotal: Int = 0,
    val currentFile: String = "",
    val files: List<OutgoingFile> = emptyList(),
    val speed: Long = 0,
    val etaSeconds: Long = -1,
    val results: List<SendOutcome> = emptyList(),
    val done: Boolean = false,
    val sampleAt: Long = 0,
    val sampleBytes: Long = 0,
) {
    val fraction: Float
        get() = if (totalBytes <= 0) 0f else (sentBytes.toFloat() / totalBytes).coerceIn(0f, 1f)
}

private fun formatSpeed(bytesPerSec: Long): String =
    if (bytesPerSec <= 0) "" else formatBytes(bytesPerSec) + "/s"

private fun formatEta(seconds: Long): String = when {
    seconds < 0 -> ""
    seconds < 60 -> "${seconds}s left"
    else -> "${seconds / 60}m ${seconds % 60}s left"
}

@Composable
private fun KeepScreenOn(enabled: Boolean) {
    val view = LocalView.current
    DisposableEffect(enabled) {
        view.keepScreenOn = enabled
        onDispose { view.keepScreenOn = false }
    }
}

private class ActiveTransfer(
    val label: String,
    val targets: List<LanTarget>,
    val items: List<SharedItem>,
    val cancel: AtomicBoolean = AtomicBoolean(false),
)

/** Builds a direct-transfer target from a favourite / manual URL. */
private fun targetFromUrl(url: String, alias: String? = null): LanTarget? {
    val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
    val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
    val port = if (uri.port > 0) uri.port else if (uri.scheme.equals("https", true)) 443 else 80
    return LanTarget(
        alias = alias?.takeIf { it.isNotBlank() } ?: urlLabel(url),
        host = host,
        port = port,
    )
}

/**
 * Send tab: pick files/media/clipboard/text/folder/app to share (they are
 * added to the embedded server's file list), browse nearby UserSend devices
 * discovered over NSD and send directly to another UserSend app.
 */
@Composable
fun SendTab(
    settings: AppSettings,
    onOpenLink: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val app = context.applicationContext as UsersendApplication
    val store = app.store
    var items by remember { mutableStateOf(store.list()) }

    fun refresh() {
        items = store.list()
    }

    fun toast(msg: String) {
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }

    val pickFiles = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            uris.forEach { store.addUri(it) }
            refresh()
            toast("${uris.size} file(s) added")
        }
    }
    val pickMedia = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            uris.forEach { store.addUri(it) }
            refresh()
            toast("${uris.size} file(s) added")
        }
    }
    val pickFolder = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) {
            val docs = TreeWalker.collectFiles(context, uri)
            if (docs.isEmpty()) {
                toast("Folder is empty")
            } else {
                docs.forEach { store.addUri(it) }
                refresh()
                toast("${docs.size} file(s) added")
            }
        }
    }

    fun pasteClipboard() {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(context)?.toString()
        if (text.isNullOrBlank()) {
            toast("Clipboard is empty")
        } else {
            store.addText(text)
            refresh()
            toast("Clipboard text added")
        }
    }

    fun shareApp() {
        val info = context.applicationInfo
        val apk = File(info.sourceDir)
        if (!apk.isFile) {
            toast("App file not found")
            return
        }
        val version = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: "beta"
        store.addLocalFile(apk, "UserSend-$version.apk", "application/vnd.android.package-archive")
        refresh()
        toast("UserSend APK added")
    }

    var showTextDialog by remember { mutableStateOf(false) }
    var showManual by remember { mutableStateOf(false) }
    var showFavourites by remember { mutableStateOf(false) }
    var openTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    var showTroubleshoot by remember { mutableStateOf(false) }
    var showSendMode by remember { mutableStateOf(false) }
    var showModeHelp by remember { mutableStateOf(false) }
    var selectedPeers by remember { mutableStateOf<Map<String, LanTarget>>(emptyMap()) }
    var activeTransfer by remember { mutableStateOf<ActiveTransfer?>(null) }
    val sendProgress = remember { MutableStateFlow(SendProgress()) }
    val scope = rememberCoroutineScope()

    val discovery = remember { NsdDiscovery(context, "probe", 0) }
    DisposableEffect(Unit) {
        discovery.discoverOnly()
        onDispose { discovery.stop() }
    }
    val peers by discovery.peers.collectAsState()
    val favKeys = settings.favourites.map { canonicalUrl(it) }.toSet()
    val peerUrls = peers.map { canonicalUrl(it.url) }.toSet()
    val favTargets = favKeys.filter { it !in peerUrls }
        .mapNotNull { key -> targetFromUrl(key, urlLabel(key))?.let { canonicalUrl(it.baseUrl) to it } }

    fun startDirectSend(targets: List<LanTarget>) {
        val selectedItems = store.list()
        if (selectedItems.isEmpty() || targets.isEmpty()) return
        val transfer = ActiveTransfer(
            label = if (targets.size == 1) targets[0].alias else "${targets.size} devices",
            targets = targets,
            items = selectedItems,
        )
        val initialFiles = selectedItems.map {
            OutgoingFile(name = it.name, size = it.size.coerceAtLeast(0))
        }
        sendProgress.value = SendProgress(
            targetName = targets[0].alias,
            targetModel = targets[0].deviceModel,
            targetCount = targets.size,
            totalBytes = initialFiles.sumOf { it.size },
            filesTotal = initialFiles.size,
            files = initialFiles,
            sampleAt = System.currentTimeMillis(),
        )
        activeTransfer = transfer
        val me = LanIdentity(
            alias = app.settings.current.alias,
            deviceModel = lanDeviceModel(),
            fingerprint = app.settings.deviceId,
            version = lanAppVersion(context),
            port = ServerRuntime.state.value.port,
        )
        scope.launch {
            val results = ArrayList<SendOutcome>()
            withContext(Dispatchers.IO) {
                targets.forEachIndexed { index, target ->
                    if (transfer.cancel.get()) {
                        results += SendOutcome("${target.alias}: Cancelled", false)
                        return@forEachIndexed
                    }
                    sendProgress.value = sendProgress.value.copy(
                        targetName = target.alias,
                        targetModel = target.deviceModel,
                        targetIndex = index,
                        sentBytes = 0,
                        filesDone = 0,
                        files = initialFiles,
                        speed = 0,
                        etaSeconds = -1,
                        sampleAt = System.currentTimeMillis(),
                        sampleBytes = 0,
                    )
                    val result = LanSender.send(
                        target = target,
                        items = selectedItems,
                        store = store,
                        me = me,
                        onProgress = { sent, total, filesDone, filesTotal ->
                            val now = System.currentTimeMillis()
                            val prev = sendProgress.value
                            val dt = now - prev.sampleAt
                            val speed = if (dt >= 400) {
                                val instant = (sent - prev.sampleBytes).coerceAtLeast(0) * 1000 / dt
                                if (prev.speed <= 0) instant else (prev.speed * 2 + instant) / 3
                            } else {
                                prev.speed
                            }
                            val eta = if (speed > 0 && total > sent) (total - sent) / speed else -1
                            val files = prev.files.mapIndexed { i, f ->
                                if (i < filesDone) {
                                    f.copy(state = OutgoingFileState.Done, sent = f.size)
                                } else {
                                    f
                                }
                            }
                            sendProgress.value = prev.copy(
                                sentBytes = sent,
                                totalBytes = total,
                                filesDone = filesDone,
                                filesTotal = filesTotal,
                                files = files,
                                speed = speed,
                                etaSeconds = eta,
                                sampleAt = if (dt >= 400) now else prev.sampleAt,
                                sampleBytes = if (dt >= 400) sent else prev.sampleBytes,
                            )
                        },
                        onFileProgress = { fileIndex, name, fileSent, fileSize ->
                            val prev = sendProgress.value
                            val files = prev.files.toMutableList()
                            if (fileIndex in files.indices) {
                                val finished = fileSize > 0 && fileSent >= fileSize
                                files[fileIndex] = files[fileIndex].copy(
                                    name = name,
                                    size = fileSize,
                                    sent = fileSent,
                                    state = if (finished) OutgoingFileState.Done
                                    else OutgoingFileState.Sending,
                                )
                            }
                            sendProgress.value = prev.copy(files = files, currentFile = name)
                        },
                        isCancelled = { transfer.cancel.get() },
                    )
                    if (result !is LanSendResult.Sent) {
                        sendProgress.value = sendProgress.value.copy(
                            files = sendProgress.value.files.map {
                                if (it.state == OutgoingFileState.Sending) {
                                    it.copy(state = OutgoingFileState.Failed)
                                } else {
                                    it
                                }
                            },
                        )
                    }
                    results += when (result) {
                        is LanSendResult.Sent ->
                            SendOutcome("Sent ${result.count} file(s) to ${target.alias}", true)
                        is LanSendResult.Declined ->
                            SendOutcome("${target.alias} declined the transfer", false)
                        is LanSendResult.TimedOut ->
                            SendOutcome("No response from ${target.alias} (timed out)", false)
                        is LanSendResult.Failed ->
                            SendOutcome("${target.alias}: ${result.message}", false)
                        is LanSendResult.Cancelled ->
                            SendOutcome("${target.alias}: Cancelled", false)
                    }
                    sendProgress.value = sendProgress.value.copy(results = results.toList())
                }
            }
            sendProgress.value = sendProgress.value.copy(
                results = results.toList(),
                done = true,
                speed = 0,
                etaSeconds = -1,
            )
        }
    }

    fun openOrSelect(name: String, target: LanTarget) {
        if (settings.sendMode == "multiple") {
            val key = canonicalUrl(target.baseUrl)
            selectedPeers = if (key in selectedPeers) selectedPeers - key else selectedPeers + (key to target)
        } else if (items.isEmpty()) {
            openTarget = name to canonicalUrl(target.baseUrl)
        } else {
            startDirectSend(listOf(target))
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        Spacer(Modifier.height(20.dp))

        if (items.isEmpty()) {
            Text(
                "Selection",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 15.dp),
            )
            val tiles: List<Triple<ImageVector, String, () -> Unit>> = listOf(
                Triple(Icons.Filled.Description, "File") { pickFiles.launch(arrayOf("*/*")) },
                Triple(Icons.Filled.Image, "Media") { pickMedia.launch(arrayOf("image/*", "video/*")) },
                Triple(Icons.Filled.ContentPaste, "Paste") { pasteClipboard() },
                Triple(Icons.Filled.Subject, "Text") { showTextDialog = true },
                Triple(Icons.Filled.Folder, "Folder") { pickFolder.launch(null) },
                Triple(Icons.Filled.Apps, "App") { shareApp() },
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 15.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                tiles.chunked(3).forEach { rowTiles ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        rowTiles.forEach { (icon, label, action) ->
                            BigButton(
                                icon = icon,
                                label = label,
                                onClick = action,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        } else {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 15.dp, end = 15.dp, bottom = 10.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.background),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 15.dp, end = 5.dp, top = 5.dp, bottom = 12.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Selection", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.weight(1f))
                        IconButton(onClick = {
                            items.forEach { store.remove(it.id) }
                            refresh()
                        }) {
                            Icon(
                                Icons.Filled.Close,
                                contentDescription = "Clear selection",
                                tint = MaterialTheme.colorScheme.secondary,
                            )
                        }
                    }
                    Text("Files: ${items.size}", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Size: ${formatBytes(items.sumOf { it.size.coerceAtLeast(0) })}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        "Tap a nearby UserSend device below to send these files directly.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(6.dp))
                    items.forEach { item ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.Filled.InsertDriveFile,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                item.name,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                formatBytes(item.size),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            IconButton(
                                onClick = {
                                    store.remove(item.id)
                                    refresh()
                                },
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(
                                    Icons.Filled.Close,
                                    contentDescription = "Remove ${item.name}",
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(end = 10.dp),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(
                            onClick = { pickFiles.launch(arrayOf("*/*")) },
                            colors = ButtonDefaults.textButtonColors(
                                contentColor = MaterialTheme.colorScheme.onSurface,
                            ),
                        ) { Text("Add") }
                    }
                }
            }
        }

        // ------------------------------------------------------ Nearby devices
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 15.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Nearby devices",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier
                    .weight(1f)
                    .padding(vertical = 10.dp),
            )
            IconButton(onClick = {
                discovery.stop()
                discovery.discoverOnly()
            }) {
                Icon(Icons.Filled.Sync, contentDescription = "Search devices")
            }
            IconButton(onClick = { showManual = true }) {
                Icon(Icons.Filled.AdsClick, contentDescription = "Manual sending")
            }
            IconButton(onClick = { showFavourites = true }) {
                Icon(Icons.Filled.Favorite, contentDescription = "Favourites")
            }
            Box {
                IconButton(onClick = { showSendMode = true }) {
                    Icon(Icons.Filled.Settings, contentDescription = "Send mode")
                }
                DropdownMenu(expanded = showSendMode, onDismissRequest = { showSendMode = false }) {
                    SendModeItem("Single recipient", settings.sendMode == "single") {
                        app.settings.setSendMode("single")
                        selectedPeers = emptyMap()
                        showSendMode = false
                    }
                    SendModeItem("Multiple recipients", settings.sendMode == "multiple") {
                        app.settings.setSendMode("multiple")
                        showSendMode = false
                    }
                    DropdownMenuItem(
                        text = { Text("Share via web") },
                        onClick = {
                            showSendMode = false
                            onOpenLink()
                        },
                    )
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Filled.HelpOutline, contentDescription = null)
                                Spacer(Modifier.width(10.dp))
                                Text("Explanation")
                            }
                        },
                        onClick = {
                            showSendMode = false
                            showModeHelp = true
                        },
                    )
                }
            }
        }

        if (peers.isEmpty() && favTargets.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 15.dp, end = 15.dp, bottom = 10.dp)
                    .alpha(0.3f),
            ) {
                DevicePlaceholderTile()
            }
        }

        peers.forEach { peer ->
            val name = peer.displayName
            val key = canonicalUrl(peer.url)
            val target = LanTarget(
                alias = name,
                host = peer.host,
                port = peer.port,
                deviceModel = peer.deviceModel,
                fingerprint = peer.fingerprint,
            )
            val subtitle = buildString {
                append("${peer.host}:${peer.port}")
                if (peer.deviceModel.isNotBlank()) append(" · ${peer.deviceModel}")
                if (peer.version.isNotBlank()) append(" · v${peer.version}")
            }
            PeerRow(
                name = name,
                subtitle = subtitle,
                favourite = key in favKeys,
                multiple = settings.sendMode == "multiple",
                selected = key in selectedPeers,
                sendHint = items.isNotEmpty(),
                onClick = { openOrSelect(name, target) },
            )
        }
        favTargets.forEach { (key, target) ->
            PeerRow(
                name = target.alias,
                subtitle = if (target.host.isNotBlank()) "Favourite · ${target.host}:${target.port}" else "Favourite",
                favourite = true,
                multiple = settings.sendMode == "multiple",
                selected = key in selectedPeers,
                sendHint = items.isNotEmpty(),
                onClick = { openOrSelect(target.alias, target) },
            )
        }

        if (settings.sendMode == "multiple" && selectedPeers.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 15.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Button(onClick = {
                    val targets = selectedPeers.values.toList()
                    val sendDirect = items.isNotEmpty()
                    selectedPeers = emptyMap()
                    if (sendDirect) {
                        startDirectSend(targets)
                    } else {
                        targets.forEach { target ->
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(canonicalUrl(target.baseUrl))))
                            }.onFailure {
                                Toast.makeText(context, "No browser found", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }) {
                    Text(
                        if (items.isEmpty()) "Open ${selectedPeers.size} in browser"
                        else "Send to ${selectedPeers.size} device(s)",
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            TextButton(onClick = { showTroubleshoot = true }) { Text("Troubleshoot") }
        }

        Text(
            "Please ensure that the desired target is also on the same Wi-Fi network.",
            style = MaterialTheme.typography.bodyMedium,
            color = Color.Gray,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 15.dp),
        )
        Spacer(Modifier.height(50.dp))
    }

    // ------------------------------------------------------------- dialogs
    if (showTextDialog) {
        TextDialog(
            onDismiss = { showTextDialog = false },
            onAdd = { text ->
                store.addText(text)
                refresh()
                toast("Text added")
            },
        )
    }
    if (showManual) {
        ManualDialog(
            onDismiss = { showManual = false },
            onOpen = { name, url ->
                val target = targetFromUrl(url, "Manual address")
                if (target != null) openOrSelect("Manual address", target)
            },
        )
    }
    if (showFavourites) {
        FavouritesDialog(
            favourites = settings.favourites,
            onAdd = { url ->
                app.settings.addFavourite(url)
                toast("Favourite added")
            },
            onRemove = { url -> app.settings.removeFavourite(url) },
            onDismiss = { showFavourites = false },
        )
    }
    openTarget?.let { (name, url) ->
        OpenTargetDialog(name = name, url = url, onDismiss = { openTarget = null })
    }
    activeTransfer?.let { transfer ->
        val progress by sendProgress.collectAsState()
        SendProgressDialog(
            transfer = transfer,
            progress = progress,
            onCancel = { transfer.cancel.set(true) },
            onDismiss = { activeTransfer = null },
        )
    }
    if (showTroubleshoot) {
        TroubleshootDialog(onDismiss = { showTroubleshoot = false })
    }
    if (showModeHelp) {
        SendModeHelpDialog(onDismiss = { showModeHelp = false })
    }
}

@Composable
private fun SendProgressDialog(
    transfer: ActiveTransfer,
    progress: SendProgress,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val running = !progress.done
    KeepScreenOn(running)
    AlertDialog(
        onDismissRequest = { if (!running) onDismiss() },
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.size(44.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Filled.Smartphone,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        if (running) "Sending…" else "Transfer finished",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        if (running) {
                            progress.targetName.ifBlank { transfer.label } +
                                progress.targetModel.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                        } else {
                            "${transfer.targets.size} device(s)"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (running) {
                    if (transfer.targets.size > 1) {
                        Text(
                            "Device ${progress.targetIndex + 1} of ${progress.targetCount}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            "${(progress.fraction * 100).roundToInt()}%",
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.weight(1f))
                        Column(horizontalAlignment = Alignment.End) {
                            val speed = formatSpeed(progress.speed)
                            if (speed.isNotEmpty()) {
                                Text(speed, style = MaterialTheme.typography.labelMedium)
                            }
                            val eta = formatEta(progress.etaSeconds)
                            if (eta.isNotEmpty()) {
                                Text(
                                    eta,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    LinearProgressIndicator(
                        progress = { progress.fraction },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "${formatBytes(progress.sentBytes)} of ${formatBytes(progress.totalBytes)} · " +
                            "${progress.filesDone}/${progress.filesTotal} file(s)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 180.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        progress.files.forEach { file -> OutgoingFileRow(file) }
                    }
                    if (transfer.cancel.get()) {
                        Text(
                            "Cancelling…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                progress.results.forEach { outcome ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            if (outcome.ok) Icons.Filled.CheckCircle else Icons.Filled.Error,
                            contentDescription = null,
                            tint = if (outcome.ok) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(outcome.text, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        },
        confirmButton = {
            if (running) {
                TextButton(onClick = onCancel) { Text("Cancel") }
            } else {
                TextButton(onClick = onDismiss) { Text("Close") }
            }
        },
    )
}

@Composable
private fun OutgoingFileRow(file: OutgoingFile) {
    val color = when (file.state) {
        OutgoingFileState.Failed -> MaterialTheme.colorScheme.error
        OutgoingFileState.Done -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            when (file.state) {
                OutgoingFileState.Done -> Icons.Filled.CheckCircle
                OutgoingFileState.Failed -> Icons.Filled.Error
                else -> Icons.Filled.InsertDriveFile
            },
            contentDescription = null,
            tint = color,
            modifier = Modifier.size(16.dp),
        )
        Text(
            file.name,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            when (file.state) {
                OutgoingFileState.Done -> "sent"
                OutgoingFileState.Failed -> "failed"
                OutgoingFileState.Sending ->
                    if (file.size > 0) "${(file.sent * 100 / file.size)}%" else "sending"
                OutgoingFileState.Pending -> formatBytes(file.size)
            },
            style = MaterialTheme.typography.labelSmall,
            color = color,
        )
    }
}

@Composable
private fun SendModeItem(label: String, selected: Boolean, onClick: () -> Unit) {
    DropdownMenuItem(
        text = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (selected) {
                    Icon(Icons.Filled.CheckCircle, contentDescription = "Selected")
                } else {
                    Spacer(Modifier.size(24.dp))
                }
                Spacer(Modifier.width(10.dp))
                Text(label)
            }
        },
        onClick = onClick,
    )
}

@Composable
private fun DevicePlaceholderTile() {
    val cs = MaterialTheme.colorScheme
    Surface(
        color = cs.secondaryContainer,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(15.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Filled.Smartphone, contentDescription = null, modifier = Modifier.size(46.dp))
            Spacer(Modifier.width(15.dp))
            Column(Modifier.weight(1f)) {
                Box(
                    Modifier
                        .width(90.dp)
                        .height(18.dp)
                        .background(cs.onSecondaryContainer, RoundedCornerShape(4.dp)),
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(
                        Modifier
                            .width(70.dp)
                            .height(22.dp)
                            .background(cs.onSecondaryContainer, RoundedCornerShape(11.dp)),
                    )
                    Box(
                        Modifier
                            .width(120.dp)
                            .height(22.dp)
                            .background(cs.onSecondaryContainer, RoundedCornerShape(11.dp)),
                    )
                }
            }
        }
    }
}

@Composable
private fun PeerRow(
    name: String,
    subtitle: String,
    favourite: Boolean,
    multiple: Boolean,
    selected: Boolean,
    sendHint: Boolean = false,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(10.dp)
    Card(
        shape = shape,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 15.dp, end = 15.dp, bottom = 10.dp)
            .clip(shape)
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(15.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (multiple) {
                Icon(
                    if (selected) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked,
                    contentDescription = if (selected) "Selected" else "Not selected",
                    tint = if (selected) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(12.dp))
            } else {
                Icon(Icons.Filled.Smartphone, contentDescription = null, modifier = Modifier.size(40.dp))
                Spacer(Modifier.width(15.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (favourite) {
                Icon(
                    Icons.Filled.Star,
                    contentDescription = "Favourite",
                    tint = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.width(6.dp))
            }
            Icon(
                if (sendHint) Icons.Filled.Send else Icons.Filled.ChevronRight,
                contentDescription = if (sendHint) "Send files" else null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun TextDialog(onDismiss: () -> Unit, onAdd: (String) -> Unit) {
    val context = LocalContext.current
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Send text") },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                placeholder = { Text("Type or paste text…") },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp),
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onAdd(text)
                    onDismiss()
                },
                enabled = text.isNotBlank(),
            ) { Text("Add") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val clip = cm.primaryClip?.takeIf { it.itemCount > 0 }
                        ?.getItemAt(0)?.coerceToText(context)?.toString()
                    if (!clip.isNullOrBlank()) text = clip
                }) { Text("Paste") }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}

@Composable
private fun ManualDialog(onDismiss: () -> Unit, onOpen: (String, String) -> Unit) {
    val context = LocalContext.current
    var url by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Manual sending") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Type the address of another UserSend device on this network, " +
                        "e.g. 192.168.43.1:5511.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    placeholder = { Text("192.168.43.1:5511") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val target = normalizeAddress(url)
                if (target == null) {
                    Toast.makeText(context, "Invalid address", Toast.LENGTH_SHORT).show()
                } else {
                    onOpen("Manual address", canonicalUrl(target))
                    onDismiss()
                }
            }) { Text("Open") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = {
                    val target = normalizeAddress(url)
                    if (target == null) {
                        Toast.makeText(context, "Invalid address", Toast.LENGTH_SHORT).show()
                    } else {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("UserSend address", target))
                        Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
                    }
                }) { Text("Copy") }
                TextButton(onClick = onDismiss) { Text("Close") }
            }
        },
    )
}

@Composable
private fun FavouritesDialog(
    favourites: Set<String>,
    onAdd: (String) -> Unit,
    onRemove: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var input by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Favourites") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Favourite devices stay in Nearby devices even when discovery does not find " +
                        "them, and may upload when Quick Save for \"Favourites\" is on.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                favourites.forEach { url ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            url,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        IconButton(onClick = { onRemove(url) }) {
                            Icon(Icons.Filled.Close, contentDescription = "Remove $url")
                        }
                    }
                }
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = { Text("Address") },
                    placeholder = { Text("192.168.1.7:5511") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val target = normalizeAddress(input) ?: return@TextButton
                    onAdd(canonicalUrl(target))
                    input = ""
                },
                enabled = input.isNotBlank(),
            ) { Text("Add") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun OpenTargetDialog(name: String, url: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(name) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(url, fontFamily = FontFamily.Monospace)
                Text(
                    "Open this address in your browser to upload or download files on that " +
                        "device. To pair, pick the number highlighted on its screen.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                }.onFailure {
                    Toast.makeText(context, "No browser found", Toast.LENGTH_SHORT).show()
                }
                onDismiss()
            }) { Text("Open in browser") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("UserSend link", url))
                    Toast.makeText(context, "Link copied", Toast.LENGTH_SHORT).show()
                }) { Text("Copy link") }
                TextButton(onClick = onDismiss) { Text("Close") }
            }
        },
    )
}

@Composable
private fun TroubleshootDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Troubleshoot") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Does the app not work as expected? Here are some common solutions:",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    "• Make sure both devices are on the same Wi-Fi network or hotspot. " +
                        "Some routers block device-to-device traffic (AP isolation) — disable it " +
                        "in the router settings if devices cannot find each other.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "• If discovery fails on a hotspot, use the manual sending button (the " +
                        "arrow button next to Search devices) and type the other device's address, " +
                        "e.g. 192.168.43.1:5511.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "• To send directly app-to-app: select files above, then tap the nearby UserSend " +
                        "device. The receiver taps Accept (or Quick Save accepts automatically).",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "• If the other device runs an older UserSend or a browser, select no files " +
                        "and tap it to open its web panel, then pick the number highlighted on its screen.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "• On the receiving device, keep UserSend open or running in the background; " +
                        "Android may pause the server if the app is force-stopped.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun SendModeHelpDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Send mode") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Single recipient: with files selected, tapping a nearby UserSend device sends " +
                        "them directly to its app. With no files selected it opens the device's web panel.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "Multiple recipients: tap several nearby devices to select them, then send the " +
                        "selected files to all of them (or open their web panels when no files are selected).",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "Share via web: opens the Receive via link sheet with this device's link " +
                        "and QR code.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}
