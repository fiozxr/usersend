package dev.fiozxr.usersend.ui

import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.fiozxr.usersend.AliasGenerator
import dev.fiozxr.usersend.AppSettings
import dev.fiozxr.usersend.ColorMode
import dev.fiozxr.usersend.ServerRuntime
import dev.fiozxr.usersend.ThemeMode
import dev.fiozxr.usersend.UsersendApplication
import dev.fiozxr.usersend.server.PairingAuth
import dev.fiozxr.usersend.service.ShareService

private fun ThemeMode.label(): String = when (this) {
    ThemeMode.SYSTEM -> "System"
    ThemeMode.LIGHT -> "Light"
    ThemeMode.DARK -> "Dark"
}

private fun ColorMode.label(): String = when (this) {
    ColorMode.SYSTEM -> "System"
    ColorMode.USERSEND -> "UserSend"
    ColorMode.OLED -> "OLED"
}

/**
 * Settings tab, laid out like the reference: General, Receive, Network and
 * Other sections, with an "Advanced settings" checkbox at the bottom.
 *
 * The server is always started automatically by the app; the Network → Server
 * row only offers restart / stop (and start when it was stopped).
 */
@Composable
fun SettingsTab(settings: AppSettings, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val app = context.applicationContext as UsersendApplication
    val store = app.settings
    val state by ServerRuntime.state.collectAsState()
    val versionName = remember {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: "0.4.0"
    }
    var dialog by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 15.dp, vertical = 40.dp),
    ) {
        Text(
            "Settings",
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.padding(start = 8.dp),
        )
        Spacer(Modifier.height(30.dp))

        // ---------------------------------------------------------- General
        SectionCard(title = "General") {
            val themeModes = ThemeMode.entries.toList()
            SettingDropdown(
                label = "Theme",
                selected = settings.themeMode.label(),
                options = themeModes.map { it.label() },
                onSelect = { index -> store.setThemeMode(themeModes[index]) },
            )
            val colorModes = ColorMode.entries.toList()
            SettingDropdown(
                label = "Color",
                selected = settings.colorMode.label(),
                options = colorModes.map { it.label() },
                onSelect = { index ->
                    val mode = colorModes[index]
                    store.setColorMode(mode)
                    if (mode == ColorMode.OLED) store.setThemeMode(ThemeMode.DARK)
                },
            )
            SettingAction(
                label = "Language",
                value = if (settings.language == "en") "English" else "System",
                onClick = { dialog = "language" },
            )
            SettingToggle(
                label = "Animations",
                value = settings.animations,
                onCheckedChange = { store.setAnimations(it) },
            )
        }
        Spacer(Modifier.height(15.dp))

        // ---------------------------------------------------------- Receive
        SectionCard(title = "Receive") {
            SettingToggle(
                label = "Quick Save",
                value = settings.quickSave,
                onCheckedChange = { store.setQuickSave(it) },
            )
            SettingToggle(
                label = "Quick Save for \"Favourites\"",
                value = settings.quickSaveFavourites,
                onCheckedChange = { store.setQuickSaveFavourites(it) },
            )
            SettingToggle(
                label = "Require PIN",
                value = settings.requirePin,
                onCheckedChange = { checked ->
                    if (checked) store.setRequirePin(true) else dialog = "pinOff"
                },
            )
            SettingAction(
                label = "Save to folder",
                value = "(Downloads)",
                onClick = { dialog = "folder" },
            )
            SettingToggle(
                label = "Save media to gallery",
                value = settings.saveMediaToGallery,
                onCheckedChange = { store.setSaveMediaToGallery(it) },
            )
            SettingToggle(
                label = "Auto Finish",
                value = settings.autoFinish,
                onCheckedChange = { store.setAutoFinish(it) },
            )
            SettingToggle(
                label = "Save to history",
                value = settings.saveToHistory,
                onCheckedChange = { store.setSaveToHistory(it) },
            )
            if (state.running && state.auth != null) {
                BlockedDevicesRows(state.auth!!)
            }
        }
        Spacer(Modifier.height(15.dp))

        // ---------------------------------------------------------- Network
        SectionCard(title = "Network") {
            SettingRow(label = if (state.running) "Server" else "Server (Offline)") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                        .background(
                            MaterialTheme.colorScheme.secondaryContainer,
                            RoundedCornerShape(5.dp),
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    if (state.running) {
                        IconButton(onClick = { ShareService.restart(context) }) {
                            Icon(Icons.Filled.Refresh, contentDescription = "Restart server")
                        }
                    } else {
                        IconButton(onClick = { ShareService.start(context) }) {
                            Icon(Icons.Filled.PlayArrow, contentDescription = "Start server")
                        }
                    }
                    IconButton(
                        onClick = { ShareService.stop(context) },
                        enabled = state.running,
                    ) {
                        Icon(Icons.Filled.Stop, contentDescription = "Stop server")
                    }
                }
            }
            SettingRow(label = "Device name") {
                ActionBoxButton(text = settings.alias, onClick = { dialog = "alias" })
            }
            if (settings.advanced) {
                SettingRow(
                    label = "Port",
                    description = "Default: 5511. Changing the port restarts the server.",
                ) {
                    ActionBoxButton(text = settings.port.toString(), onClick = { dialog = "port" })
                }
            }
        }
        Spacer(Modifier.height(15.dp))

        // ------------------------------------------------------------ Other
        SectionCard(title = "Other") {
            SettingAction(label = "About UserSend", value = "Open", onClick = { dialog = "about" })
            SettingAction(label = "Support UserSend", value = "Donate", onClick = { dialog = "support" })
            SettingAction(label = "Privacy Policy", value = "Open", onClick = { dialog = "privacy" })
        }
        Spacer(Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Advanced settings")
            Spacer(Modifier.width(10.dp))
            Checkbox(
                checked = settings.advanced,
                onCheckedChange = { store.setAdvanced(it) },
            )
        }

        Spacer(Modifier.height(20.dp))
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                "UserSend",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(5.dp))
            Text("Version: $versionName")
            Text("© 2026 Fiozxr")
            TextButton(onClick = { dialog = "changelog" }) {
                Icon(Icons.Filled.History, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Changelog")
            }
        }
        Spacer(Modifier.height(60.dp))
    }

    // ------------------------------------------------------------- dialogs
    when (dialog) {
        "language" -> LanguageDialog(
            current = settings.language,
            onSelect = { store.setLanguage(it) },
            onDismiss = { dialog = null },
        )

        "pinOff" -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Turn off Require PIN?") },
            text = {
                Text(
                    "Anyone on this Wi-Fi / hotspot will be able to open your link and " +
                        "download or upload files without picking the pairing code.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    store.setRequirePin(false)
                    dialog = null
                }) { Text("Turn off") }
            },
            dismissButton = {
                TextButton(onClick = { dialog = null }) { Text("Cancel") }
            },
        )

        "folder" -> InfoTextDialog(
            title = "Save to folder",
            text = "Uploaded files are saved to:\n\n${app.store.receivedDir.absolutePath}\n\n" +
                "They stay on this device and are also listed in History while " +
                "\"Save to history\" is on.",
            onDismiss = { dialog = null },
        )

        "alias" -> AliasDialog(
            current = settings.alias,
            onSave = { newAlias ->
                val trimmed = newAlias.trim()
                if (trimmed.isNotEmpty() && trimmed != settings.alias) {
                    store.setAlias(trimmed)
                    if (ServerRuntime.state.value.running) ShareService.restart(context)
                }
            },
            onDismiss = { dialog = null },
        )

        "port" -> PortDialog(
            current = settings.port,
            onSave = { newPort ->
                if (newPort != settings.port) {
                    store.setPort(newPort)
                    if (ServerRuntime.state.value.running) ShareService.restart(context, newPort)
                }
            },
            onDismiss = { dialog = null },
        )

        "about" -> InfoTextDialog(
            title = "About UserSend",
            text = "UserSend\nVersion: $versionName\n\n" +
                "Local file sharing over your Wi-Fi network. Your phone runs a tiny web " +
                "server so any device with a browser can download, stream and upload " +
                "files — no app and no internet connection required.",
            onDismiss = { dialog = null },
        )

        "support" -> InfoTextDialog(
            title = "Support UserSend",
            text = "UserSend is free, has no ads and no tracking.\n\n" +
                "The best way to support it is to share it with people who need to move " +
                "files between phones and computers on the same Wi-Fi. Every transfer " +
                "stays on your local network.",
            onDismiss = { dialog = null },
        )

        "privacy" -> InfoTextDialog(
            title = "Privacy Policy",
            text = "UserSend does not collect, store or send any personal data.\n\n" +
                "• Files are transferred directly between devices on your local network.\n" +
                "• The embedded server stays on your Wi-Fi / hotspot and needs no internet.\n" +
                "• Pairing codes are shown only on this device and rotate after every attempt.\n" +
                "• Settings and receive history are stored only on this device.",
            onDismiss = { dialog = null },
        )

        "changelog" -> InfoTextDialog(
            title = "Changelog",
            text = "0.4.0\n" +
                "• First stable release (beta is over)\n" +
                "• Direct app-to-app transfer between nearby UserSend devices\n" +
                "• Nearby scan shows device names, models and app versions\n" +
                "• Incoming transfers can be accepted or declined in the app\n" +
                "• 3 wrong pairing numbers block the browser; unblock in Settings\n" +
                "• Web panel now lists UserSend hosts on the network instead of sessions\n\n" +
                "0.3.0-beta\n" +
                "• New Receive / Send / Settings layout\n" +
                "• Server starts automatically with the app\n" +
                "• Animated paper-plane home icon\n" +
                "• Quick Save, Require PIN, port, theme & colour settings\n" +
                "• Nearby device favourites and send modes\n\n" +
                "0.2.0-beta\n" +
                "• Code-pairing login, connected devices and activity feed\n" +
                "• New web panel\n\n" +
                "0.1.0-beta\n" +
                "• First release: LAN web server with download, streaming and upload",
            onDismiss = { dialog = null },
        )
    }
}

/** Blocked browsers (after 3 wrong pairing picks) with an Unblock action. */
@Composable
private fun BlockedDevicesRows(auth: PairingAuth) {
    val snapshot by auth.state.collectAsState()
    val blocked = snapshot.blocked
    if (blocked.isEmpty()) return
    blocked.forEach { client ->
        SettingRow(
            label = client.label,
            description = "Blocked after 3 wrong numbers · ${client.ip}",
        ) {
            ActionBoxButton(text = "Unblock", onClick = { auth.unblock(client.ip) })
        }
    }
    if (blocked.size > 1) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 10.dp),
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(onClick = { auth.unblockAll() }) { Text("Unblock all (${blocked.size})") }
        }
    }
}

@Composable
private fun LanguageDialog(
    current: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Language") },
        text = {
            Column {
                listOf("system" to "System", "en" to "English").forEach { (code, label) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                onSelect(code)
                                onDismiss()
                            }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = current == code, onClick = {
                            onSelect(code)
                            onDismiss()
                        })
                        Text(label)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun AliasDialog(
    current: String,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Device name") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("Device name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row {
                    TextButton(onClick = { text = AliasGenerator.random() }) { Text("Random") }
                    TextButton(onClick = {
                        text = Build.MODEL?.trim().orEmpty().ifEmpty { "Android" }
                    }) { Text("System name") }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onSave(text)
                    onDismiss()
                },
                enabled = text.isNotBlank(),
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun PortDialog(
    current: Int,
    onSave: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var text by remember { mutableStateOf(current.toString()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Port") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.filter { ch -> ch.isDigit() }.take(5) },
                    label = { Text("Port") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "Default: 5511. Use a value between 1024 and 65535.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val port = text.trim().toIntOrNull()
                if (port == null || port !in 1024..65535) {
                    Toast.makeText(context, "Enter a port between 1024 and 65535", Toast.LENGTH_SHORT).show()
                } else {
                    onSave(port)
                    onDismiss()
                }
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun InfoTextDialog(title: String, text: String, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}
