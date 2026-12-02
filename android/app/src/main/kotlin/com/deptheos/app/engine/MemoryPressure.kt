package com.deptheos.app.engine

import android.content.ComponentCallbacks2
import android.content.res.Configuration
import androidx.compose.runtime.snapshotFlow
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.Running
import com.deptheos.app.model.Screen
import com.deptheos.app.ui.viewer.PictureTiles
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import uniffi.deptheos_ffi.MemoryShed
import uniffi.deptheos_ffi.memoryReading
import uniffi.deptheos_ffi.shedMemory

private val stateLog = AppLog("state")

/**
 * The system's memory pressure, as iOS's `Model/MemoryPressure.swift`
 * (ADR-164): the engine sheds at once (`shedMemory`), then the app. A
 * moderate shed (the window hidden, or memory getting short) trims the
 * Library's thumbnails to those in view and the viewer's and Retouch's
 * tiles to those drawn; a critical one (memory short, or
 * the process in the background list the system ends first), or any shed
 * while a stack runs, also lets go of the viewer's pictures while the
 * Library is over them, made again when Stacking is back. If memory keeps
 * falling, the engine stops the stack before the system ends the app
 * (ADR-111). Called on the main thread.
 */
class MemoryPressure(private val model: AppModel) : ComponentCallbacks2 {
    /** Waits for Stacking to come back, to make the viewer's pictures again. */
    private var remake: Job? = null

    override fun onTrimMemory(level: Int) {
        shed(shedFor(level) ?: return)
    }

    @Deprecated("Superseded by onTrimMemory; still called on Android 13")
    override fun onLowMemory() = shed(MemoryShed.CRITICAL)

    override fun onConfigurationChanged(newConfig: Configuration) = Unit

    private fun shed(level: MemoryShed) {
        shedMemory(level)
        val stackRuns = model.running !is Running.Idle
        val during = if (stackRuns) " while stacking" else ""
        stateLog.info { "memory ${level.name.lowercase()}$during: ${memoryReading()}; dropping thumbnails out of view" }
        model.history.shedThumbnails()
        model.frames.shedThumbnails()
        model.adjust.shed(level)
        model.paint.shed()
        PictureTiles.shed()
        if ((stackRuns || level == MemoryShed.CRITICAL) && model.screen != Screen.Stacking) letGoOfViewer()
    }

    /** The viewer's frame, compare, level result and maps, not on screen under the Library, go until Stacking shows again. */
    private fun letGoOfViewer() {
        val viewer = model.viewer
        listOf(viewer.frame, viewer.aligned, viewer.level, viewer.map, viewer.lit).forEach { it.clear() }
        if (remake?.isActive == true) return
        remake = model.scope.launch {
            snapshotFlow { model.screen }.first { it == Screen.Stacking }
            viewer.refresh()
        }
    }

    private companion object {
        /**
         * Android 14 and later send only the window hidden and the
         * background list; Android 13 also sends the running levels.
         */
        @Suppress("DEPRECATION")
        fun shedFor(level: Int): MemoryShed? = when {
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> MemoryShed.CRITICAL
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> MemoryShed.MODERATE
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> MemoryShed.CRITICAL
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> MemoryShed.MODERATE
            else -> null
        }
    }
}
