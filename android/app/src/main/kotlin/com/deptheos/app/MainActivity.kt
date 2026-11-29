package com.deptheos.app

import android.Manifest
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.core.content.IntentCompat
import com.deptheos.app.model.Presented
import com.deptheos.app.model.Screen
import com.deptheos.app.model.receiveShared
import com.deptheos.app.ui.AppRoot
import com.deptheos.app.ui.DeptheosTheme
import com.deptheos.app.ui.ScreenGamut

/** The one window: the app's screens over the process's model. */
class MainActivity : ComponentActivity() {
    /** The system's question for the ongoing notification of a stack or export (`ContinuedWork`). */
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        (application as DeptheosApp).continued.notificationsAnswered(it)
    }
    private val asker = { askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        (application as DeptheosApp).continued.askNotifications = asker
        enableEdgeToEdge()
        ScreenGamut.follow(this)
        val model = (application as DeptheosApp).model
        setContent {
            // Stacking and the camera are black in either theme; the theme is read again as the configuration changes (`uiMode`).
            val systemDark = isSystemInDarkTheme()
            val darkBars = systemDark || model.screen == Screen.Stacking || model.presented is Presented.Camera
            // Set again as the system's theme changes, which resets the icons to its own.
            LaunchedEffect(darkBars, systemDark) { barIcons(darkBars) }
            DeptheosTheme {
                AppRoot(model)
            }
        }
        // Made again (or from Recents), the share was received already.
        if (savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) receive(intent)
    }

    /** The system bars' icons light over a dark screen, dark over a light one; the navigation bar's scrim as `enableEdgeToEdge`'s. */
    private fun barIcons(dark: Boolean) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { dark },
            navigationBarStyle = SystemBarStyle.auto(LIGHT_SCRIM, DARK_SCRIM) { dark },
        )
    }

    override fun onDestroy() {
        val continued = (application as DeptheosApp).continued
        if (continued.askNotifications === asker) continued.askNotifications = null
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    /** Images shared to Deptheos or opened with it go into a new stack, copied in while this window holds their grant. */
    private fun receive(intent: Intent) {
        val images: List<Uri> = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE ->
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            Intent.ACTION_VIEW -> listOfNotNull(intent.data)
            else -> emptyList()
        }
        (application as DeptheosApp).model.receiveShared(images.filter { it.scheme == "content" })
    }

    private companion object {
        val LIGHT_SCRIM = Color.argb(0xe6, 0xFF, 0xFF, 0xFF)
        val DARK_SCRIM = Color.argb(0x80, 0x1b, 0x1b, 0x1b)
    }
}
