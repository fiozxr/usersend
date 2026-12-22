package dev.fiozxr.usersend

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import dev.fiozxr.usersend.ui.HistoryDialog
import dev.fiozxr.usersend.ui.IncomingTransferDialog
import dev.fiozxr.usersend.ui.ReceiveTab
import dev.fiozxr.usersend.ui.SendTab
import dev.fiozxr.usersend.ui.SettingsTab
import dev.fiozxr.usersend.ui.link.LinkSheet
import dev.fiozxr.usersend.ui.theme.UserSendTheme

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestNotificationsIfNeeded()
        setContent {
            val app = application as UsersendApplication
            val settings by app.settings.state.collectAsState()
            UserSendTheme(themeMode = settings.themeMode, colorMode = settings.colorMode) {
                App()
            }
        }
    }

    private fun requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
        }
    }
}

/**
 * Three-tab shell matching the reference: Receive (home), Send and Settings.
 * The sharing server is started automatically by [UsersendApplication] when
 * the app comes to the foreground, so there is no start/stop button here.
 */
@Composable
fun App() {
    val context = LocalContext.current
    val app = context.applicationContext as UsersendApplication
    val settings by app.settings.state.collectAsState()
    val incoming by app.incoming.pendingRequests.collectAsState()
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var showLinkSheet by rememberSaveable { mutableStateOf(false) }
    var showHistory by rememberSaveable { mutableStateOf(false) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.background) {
                val itemColors = NavigationBarItemDefaults.colors(
                    selectedIconColor = MaterialTheme.colorScheme.onSurface,
                    selectedTextColor = MaterialTheme.colorScheme.onSurface,
                    indicatorColor = MaterialTheme.colorScheme.surfaceVariant,
                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = {
                        BadgedBox(
                            badge = {
                                if (incoming.isNotEmpty()) {
                                    Badge { Text("${incoming.size}") }
                                }
                            },
                        ) {
                            Icon(Icons.Filled.Wifi, contentDescription = null)
                        }
                    },
                    label = { Text("Receive") },
                    colors = itemColors,
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null) },
                    label = { Text("Send") },
                    colors = itemColors,
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Filled.Settings, contentDescription = null) },
                    label = { Text("Settings") },
                    colors = itemColors,
                )
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            when (selectedTab) {
                0 -> ReceiveTab(
                    settings = settings,
                    onOpenLink = { showLinkSheet = true },
                    onOpenHistory = { showHistory = true },
                )
                1 -> SendTab(
                    settings = settings,
                    onOpenLink = { showLinkSheet = true },
                )
                else -> SettingsTab(settings = settings)
            }
        }
    }

    if (showLinkSheet) {
        LinkSheet(onDismiss = { showLinkSheet = false })
    }
    if (showHistory) {
        HistoryDialog(onDismiss = { showHistory = false })
    }
    incoming.firstOrNull()?.let { request ->
        IncomingTransferDialog(
            request = request,
            onAccept = { app.incoming.accept(request.id) },
            onDecline = { app.incoming.decline(request.id) },
        )
    }
}
