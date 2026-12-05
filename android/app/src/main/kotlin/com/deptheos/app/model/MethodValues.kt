package com.deptheos.app.model

import androidx.annotation.MainThread
import uniffi.deptheos_ffi.Algorithm
import uniffi.deptheos_ffi.RawBackend
import uniffi.deptheos_ffi.StackSettings
import uniffi.deptheos_ffi.WorkingInfo
import uniffi.deptheos_ffi.algorithmRanges

/** A stacking method, as Stack Settings' switch picks it. */
enum class Method {
    PYRAMID, DEPTH, WAVELET;

    companion object {
        fun of(algorithm: Algorithm): Method = when (algorithm) {
            is Algorithm.Pyramid -> PYRAMID
            is Algorithm.Depth -> DEPTH
            is Algorithm.Wavelet -> WAVELET
        }
    }
}

/**
 * Every method's values, kept while another is chosen, so switching back
 * finds them as they were. The chosen method and its values are the
 * working version's settings (`AppModel.working`); these are the others'.
 * Ranges and defaults are the engine's (ADR-150).
 */
@MainThread
class MethodValues {
    val ranges = algorithmRanges()

    private var pyramid = Algorithm.Pyramid(ranges.smoothness.defaultValue)
    private var depth = Algorithm.Depth(ranges.radius.defaultValue, ranges.smoothing.defaultValue, ranges.blendRange.defaultValue, ranges.confidenceEdges)
    private var wavelet = Algorithm.Wavelet(ranges.denoise.defaultValue, 0u)

    /** `method` with its kept values. */
    fun of(method: Method): Algorithm = when (method) {
        Method.PYRAMID -> pyramid
        Method.DEPTH -> depth
        Method.WAVELET -> wavelet
    }

    fun keep(algorithm: Algorithm) {
        when (algorithm) {
            is Algorithm.Pyramid -> pyramid = algorithm
            is Algorithm.Depth -> depth = algorithm
            is Algorithm.Wavelet -> wavelet = algorithm
        }
    }

    /** Every method's values to its default. */
    fun reset() {
        pyramid = Algorithm.Pyramid(ranges.smoothness.defaultValue)
        depth = Algorithm.Depth(ranges.radius.defaultValue, ranges.smoothing.defaultValue, ranges.blendRange.defaultValue, ranges.confidenceEdges)
        wavelet = Algorithm.Wavelet(ranges.denoise.defaultValue, 0u)
    }

    /**
     * `to` as the working version: its method's values kept here; with no
     * settings, `now`'s. LibRaw is the one RAW decoder here (ADR-131).
     */
    fun filled(to: WorkingInfo, now: StackSettings): WorkingInfo {
        val settings = (to.settings ?: now).copy(rawDecoder = RawBackend.LIB_RAW)
        keep(settings.algorithm)
        return if (settings == to.settings) to else to.copy(settings = settings)
    }
}
