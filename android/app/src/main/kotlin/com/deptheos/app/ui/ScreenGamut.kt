package com.deptheos.app.ui

import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.core.util.Consumer
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.deptheos.app.engine.AppLog
import uniffi.deptheos_ffi.ScreenSpace
import uniffi.deptheos_ffi.setScreenSpace

/**
 * Tells the engine the space the window's screen shows (ADR-172): on a
 * wide-gamut screen the window is put in wide color and the engine draws
 * Display P3; otherwise the window keeps its default mode and the engine
 * draws sRGB, so an sRGB screen shows exactly what it did. Read as the
 * window starts and whenever its display changes (another display, the
 * window moved to one). Pictures shown before keep their tags, which the
 * system converts; the next picture is drawn in the new space.
 */
object ScreenGamut {
    private val log = AppLog("display")

    /** What the engine was last told; on the main thread only. */
    private var told: ScreenSpace? = null

    fun follow(activity: ComponentActivity) {
        val displays = activity.getSystemService(DisplayManager::class.java)
        val changed = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == activity.display?.displayId) tell(activity)
            }
        }
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                displays.registerDisplayListener(changed, Handler(Looper.getMainLooper()))
                tell(activity)
            }

            override fun onStop(owner: LifecycleOwner) = displays.unregisterDisplayListener(changed)
        })
        activity.addOnConfigurationChangedListener(Consumer<Configuration> { tell(activity) })
    }

    private fun tell(activity: Activity) {
        val wide = activity.display?.isWideColorGamut == true &&
            activity.resources.configuration.isScreenWideColorGamut
        val mode = if (wide) ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT else ActivityInfo.COLOR_MODE_DEFAULT
        if (activity.window.colorMode != mode) activity.window.colorMode = mode
        val space = if (wide) ScreenSpace.DISPLAY_P3 else ScreenSpace.SRGB
        if (space == told) return
        log.info { "screen: $told → $space" }
        told = space
        setScreenSpace(space)
    }
}
