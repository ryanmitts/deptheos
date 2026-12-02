package com.deptheos.app.camera

import android.content.Context
import androidx.annotation.MainThread
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import com.deptheos.app.engine.AppLog
import com.deptheos.app.engine.Blocking
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import uniffi.deptheos_ffi.captureOfferedRates

private val log = AppLog("camera")

/**
 * The camera's choices, kept under iOS's keys in a store of their own,
 * read when the camera first opens and written on the background lane,
 * the newest only.
 */
@MainThread
class CameraPreferences(context: Context) {
    private val scope = Blocking.backgroundScope()
    private val store = PreferenceDataStoreFactory.create(scope = scope) {
        context.preferencesDataStoreFile("camera")
    }
    private val pending = Channel<CameraChoices>(Channel.CONFLATED)
    /** As last read or saved, so the camera opened again finds its newest choices. */
    private var cached: CameraChoices? = null

    init {
        scope.launch {
            for (next in pending) {
                try {
                    store.edit { write(it, next) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.error { "camera choices not written: ${e.message}" }
                }
            }
        }
    }

    /** What is stored, over the defaults, in its ranges. */
    suspend fun load(): CameraChoices {
        cached?.let { return it }
        val from = try {
            store.data.first()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error { "camera choices not read, the defaults used: ${e.message}" }
            return CameraChoices()
        }
        return read(from).also { cached = it }
    }

    fun save(choices: CameraChoices) {
        cached = choices
        pending.trySend(choices)
    }

    private object Key {
        val mode = stringPreferencesKey("CameraMode")
        val rate = intPreferencesKey("BurstFramesPerSecond")
        val frames = intPreferencesKey("BracketFrames")
        val step = floatPreferencesKey("BracketStep")
        val near = floatPreferencesKey("BracketNear")
        val delay = intPreferencesKey("BracketDelay")
        val format = stringPreferencesKey("PhotoFormat")
        val resolution = intPreferencesKey("PhotoResolution")
        val lens = stringPreferencesKey("CameraLens")
        val peaking = booleanPreferencesKey("CameraPeaking")
        val torch = floatPreferencesKey("CameraTorchLevel")
        val method = stringPreferencesKey("CaptureAlgorithm")
        val live = booleanPreferencesKey("CameraLiveStack")
        val liveShown = stringPreferencesKey("CameraLiveStackShown")
    }

    private fun read(from: Preferences): CameraChoices {
        val d = CameraChoices()
        return CameraChoices(
            mode = CaptureMode.entries.firstOrNull { it.stored == from[Key.mode] } ?: d.mode,
            framesPerSecond = from[Key.rate]?.takeIf { it >= 0 && it.toUInt() in captureOfferedRates(null) } ?: d.framesPerSecond,
            bracketFrames = from[Key.frames]?.takeIf { it in CameraChoices.BRACKET_COUNTS } ?: d.bracketFrames,
            bracketStep = from[Key.step]?.coerceIn(CameraChoices.STEP_MIN, CameraChoices.STEP_MAX) ?: d.bracketStep,
            bracketNear = from[Key.near]?.coerceIn(0f, CameraChoices.NEAR_MAX) ?: d.bracketNear,
            bracketDelay = from[Key.delay]?.takeIf { it in CameraChoices.DELAYS } ?: d.bracketDelay,
            format = PhotoFormat.entries.firstOrNull { it.stored == from[Key.format] } ?: d.format,
            resolution = PhotoResolution.entries.firstOrNull { it.stored == from[Key.resolution] } ?: d.resolution,
            lens = from[Key.lens] ?: d.lens,
            peaking = from[Key.peaking] ?: d.peaking,
            torchLevel = from[Key.torch]?.takeIf { it in CameraChoices.TORCH_LEVELS } ?: d.torchLevel,
            method = from[Key.method]?.let(::storedMethod) ?: d.method,
            liveStack = from[Key.live] ?: d.liveStack,
            liveStackShown = LiveStackShown.entries.firstOrNull { it.stored == from[Key.liveShown] } ?: d.liveStackShown,
        )
    }

    private fun write(to: MutablePreferences, from: CameraChoices) {
        to[Key.mode] = from.mode.stored
        to[Key.rate] = from.framesPerSecond
        to[Key.frames] = from.bracketFrames
        to[Key.step] = from.bracketStep
        to[Key.near] = from.bracketNear
        to[Key.delay] = from.bracketDelay
        to[Key.format] = from.format.stored
        to[Key.resolution] = from.resolution.stored
        to[Key.lens] = from.lens
        to[Key.peaking] = from.peaking
        to[Key.torch] = from.torchLevel
        to[Key.method] = from.method.lowercase()
        to[Key.live] = from.liveStack
        to[Key.liveShown] = from.liveStackShown.stored
    }

    /** iOS keeps "pyramid", "depth" or "wavelet". */
    private fun storedMethod(stored: String): String? =
        listOf("PYRAMID", "DEPTH", "WAVELET").firstOrNull { it.equals(stored, ignoreCase = true) }
}
