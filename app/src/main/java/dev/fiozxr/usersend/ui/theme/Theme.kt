package dev.fiozxr.usersend.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import dev.fiozxr.usersend.ColorMode
import dev.fiozxr.usersend.ThemeMode

/**
 * Material 3 theme. "System" uses the M3 baseline palettes (dark surface
 * #1D1B20, matching the reference screenshots), "OLED" blacks out the
 * background in dark mode, and "UserSend" uses the brand blue from the app
 * icon.
 */
@Composable
fun UserSendTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    colorMode: ColorMode = ColorMode.SYSTEM,
    content: @Composable () -> Unit,
) {
    val dark = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val darkBase = darkColorScheme(
        background = Color(0xFF1D1B20),
        surface = Color(0xFF1D1B20),
        surfaceContainerLow = Color(0xFF1D1B20),
    )
    val base = if (dark) darkBase else lightColorScheme()
    val scheme = when (colorMode) {
        ColorMode.SYSTEM -> base
        ColorMode.OLED -> if (dark) {
            base.copy(
                surface = Color.Black,
                background = Color.Black,
                surfaceContainerLow = Color.Black,
            )
        } else {
            base
        }
        ColorMode.USERSEND -> if (dark) {
            darkColorScheme(
                primary = Color(0xFF9BD7FF),
                onPrimary = Color(0xFF00344C),
                primaryContainer = Color(0xFF004C6B),
                onPrimaryContainer = Color(0xFFC9E8FF),
                secondary = Color(0xFFB8C8DB),
                onSecondary = Color(0xFF233240),
                secondaryContainer = Color(0xFF3A4855),
                onSecondaryContainer = Color(0xFFD4E4F7),
                tertiary = Color(0xFFD0BDFD),
                onTertiary = Color(0xFF38265C),
                tertiaryContainer = Color(0xFF4F3D74),
                onTertiaryContainer = Color(0xFFEBE0FF),
                background = Color(0xFF10161B),
                surface = Color(0xFF10161B),
                surfaceContainerLow = Color(0xFF10161B),
            )
        } else {
            lightColorScheme(
                primary = Color(0xFF00658F),
                onPrimary = Color.White,
                primaryContainer = Color(0xFFC7E7FF),
                onPrimaryContainer = Color(0xFF001E2E),
                secondary = Color(0xFF4E616E),
                onSecondary = Color.White,
                secondaryContainer = Color(0xFFCFE6F5),
                onSecondaryContainer = Color(0xFF091E29),
                tertiary = Color(0xFF615A7A),
                onTertiary = Color.White,
                tertiaryContainer = Color(0xFFE7DFFF),
                onTertiaryContainer = Color(0xFF1D1835),
            )
        }
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
