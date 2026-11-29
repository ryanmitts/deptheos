package com.deptheos.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext

/** Material 3 in the system's light or dark and its colors. */
@Composable
fun DeptheosTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    // The chrome takes the system's own colors; the photo's are the user's.
    val scheme = if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    MaterialTheme(colorScheme = scheme, content = content)
}

/** Always-dark Material 3 using the system's dynamic dark palette (for viewer/editor screens). */
@Composable
fun DeptheosDarkTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    MaterialTheme(colorScheme = dynamicDarkColorScheme(context), content = content)
}

/** Neutral dark backdrop behind photos (`design/tokens.json` `viewer`). */
internal val ViewerBackground = Color(0xFF1A1A1A)

/** Translucent dark HUD surface over photos (`design/tokens.json` `hud`, `hud-border`, `hud-text`). */
internal val HudBackground = Color(0xD9121418)
internal val HudBorder = Color(0x26FFFFFF)
internal val HudText = Color(0xFFF3F5F7)

/** A screen's content clear of the system bars, the cutout and the keyboard. */
internal val ScreenInsets: WindowInsets
    @Composable get() = WindowInsets.safeDrawing

/** A top bar clear of the status bar and, in landscape, the cutout. */
internal val TopBarInsets: WindowInsets
    @Composable get() = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top)

/** Excluded, missing or unreadable: orange, at 4.5:1 or more on the surfaces of the theme in effect. */
internal val WarningColor: Color
    @Composable get() = if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) Color(0xFFFF9F0A) else Color(0xFF9A4F00)
