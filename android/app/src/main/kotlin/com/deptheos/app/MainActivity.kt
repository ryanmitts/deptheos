package com.deptheos.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.deptheos.app.ui.AppRoot
import com.deptheos.app.ui.DeptheosTheme
import com.deptheos.app.ui.ScreenGamut

/** The one window: the app's screens over the process's model. */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        ScreenGamut.follow(this)
        val model = (application as DeptheosApp).model
        setContent {
            DeptheosTheme {
                AppRoot(model)
            }
        }
    }
}
