package com.deptheos.app.engine

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.res.Configuration
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.Running
import com.deptheos.app.model.Screen
import com.deptheos.app.ui.viewer.PictureTiles
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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
 * Library is over them, made again when Stacking is back. A critical shed
 * in front sends Adjust away; Android says nothing when the pressure ends,
 * so the system's memory is read until it is no longer low, and Adjust
 * comes back then, as on iOS (ADR-153). If memory keeps falling, the
 * engine stops the stack before the system ends the app (ADR-111). Called
 * on the main thread.
 */
class MemoryPressure(private val model: AppModel) : ComponentCallbacks2 {
    /** Waits for Stacking to come back, to make the viewer's pictures again. */
    private var remake: Job? = null

    /** Waits, in front, for memory to be no longer low, to bring Adjust back. */
    private var recover: Job? = null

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
        if (level == MemoryShed.CRITICAL && inFront()) awaitNormal()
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

    /** Adjust back once memory is no longer low, if the app is still in front; back in front later, `onStart` brings it. */
    private fun awaitNormal() {
        if (recover?.isActive == true) return
        val activities = model.context.getSystemService(ActivityManager::class.java) ?: return
        recover = model.scope.launch {
            val low = suspend {
                Blocking.run(urgent = false) { ActivityManager.MemoryInfo().also(activities::getMemoryInfo).lowMemory }
            }
            if (!memoryNormalInFront(low, ::inFront) { delay(NORMAL_CHECK_MS) }) return@launch
            stateLog.info { "memory normal: ${memoryReading()}" }
            model.adjust.back()
        }
    }

    private fun inFront() = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    private companion object {
        /** How often memory is read after a critical shed in front. */
        const val NORMAL_CHECK_MS = 2_000L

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

/**
 * Waits until memory is no longer `low`, read after each `wait`: true
 * once it isn't while still `inFront`, false once the app has left.
 */
internal suspend fun memoryNormalInFront(low: suspend () -> Boolean, inFront: () -> Boolean, wait: suspend () -> Unit): Boolean {
    while (true) {
        wait()
        if (!inFront()) return false
        if (!low()) return true
    }
}
