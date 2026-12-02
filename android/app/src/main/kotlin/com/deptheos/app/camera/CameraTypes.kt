package com.deptheos.app.camera

import android.content.Context
import androidx.annotation.StringRes
import com.deptheos.app.R
import uniffi.deptheos_ffi.CaptureFormat
import uniffi.deptheos_ffi.CaptureResolution

/** The two kinds of burst (ADR-162). `stored` is what the preferences keep, iOS's: it never changes. */
enum class CaptureMode(val stored: String, @StringRes val label: Int) {
    /** Focus fixed while the shutter is held; the phone moves the focal plane through the subject. */
    SWEEP("sweep", R.string.camera_mode_sweep),
    /** The phone still, the lens stepped from the first frame's focus out, one photo a settled step. */
    BRACKET("bracket", R.string.camera_mode_bracket),
}

/** What a burst's photos are saved as. `stored` never changes. */
enum class PhotoFormat(val stored: String, @StringRes val label: Int, val extension: String) {
    /** The camera's processed photo, 8-bit. */
    JPEG("jpeg", R.string.camera_format_jpeg, "jpg"),
    /** The camera's processed photo in HEIF, where the camera writes it. */
    HEIC("heic", R.string.camera_format_heic, "heic"),
    /**
     * The sensor's Bayer data as a DNG (`DngCreator`): linear, with none of
     * the camera's per-frame tone mapping, noise reduction or sharpening,
     * so frames differ only in focus.
     */
    RAW("raw", R.string.camera_format_raw, "dng"),
    ;

    /** As the engine's capture rules know it. */
    val capture: CaptureFormat get() = when (this) {
        JPEG -> CaptureFormat.JPEG
        HEIC -> CaptureFormat.HEIC
        RAW -> CaptureFormat.RAW
    }
}

/** Where the stack so far shows while a burst is stacked as it is shot (ADR-176). `stored` never changes. */
enum class LiveStackShown(val stored: String, @StringRes val label: Int) {
    /** Small, in a corner of the viewfinder. */
    CORNER("corner", R.string.camera_live_shown_corner),
    /** In the viewfinder's place, the camera's picture small in the corner. */
    LARGE("large", R.string.camera_live_shown_large),
    HIDDEN("hidden", R.string.camera_live_shown_off),
}

/** A photo size, as the menu names it: about 12 MP, or the largest where it is 40 MP or more. */
enum class PhotoResolution(val stored: Int) {
    TWELVE(12), LARGEST(48),
    ;

    /** As the engine's capture rules know it. */
    val capture: CaptureResolution get() = when (this) {
        TWELVE -> CaptureResolution.TWELVE
        LARGEST -> CaptureResolution.LARGEST
    }
}

/** A back camera the photographer can pick, as its button shows it. */
data class LensChoice(
    /** The camera's id, or its physical camera's under a logical one; stable across launches. */
    val id: String,
    /** Against the main camera: "0.6×", "1×", "3×". */
    val label: String,
)

/** As auto exposure has it. */
data class Exposure(
    /** Seconds. */
    val duration: Double,
    val iso: Int,
) {
    /** The shutter time or ISO by more than 3%. */
    fun differs(from: Exposure): Boolean =
        kotlin.math.abs(duration / from.duration - 1) > 0.03 ||
            kotlin.math.abs(iso.toDouble() / maxOf(from.iso, 1) - 1) > 0.03
}

/** How a kept burst came out. */
sealed interface BurstOutcome {
    /** Every frame it set out to take. */
    data object Complete : BurstOutcome

    /**
     * `taken` frames on disk short of the plan: a bracket of `planned`
     * steps with a step whose photo failed every try (no `why`), or any
     * burst cut short with two frames or more (`why`).
     */
    data class Partial(val taken: Int, val planned: Int?, val why: String?) : BurstOutcome
}

/** Why a burst wasn't kept, or was cut short: each with the sentence the camera shows. */
sealed class BurstError(@StringRes private val id: Int) : Exception() {
    open fun text(context: Context): String = context.getString(id)

    /** Interrupted (another app, the app sent away) or stopped by an error. */
    class Interrupted : BurstError(R.string.camera_burst_interrupted)

    /** `MAX_FAILED_IN_ROW` drops in a row. */
    class FramesDropped : BurstError(R.string.camera_frames_dropped)

    /** Free space fell below `SPACE_RESERVE`. */
    class OutOfSpace : BurstError(R.string.camera_out_of_space)

    /** The lens couldn't be set for a bracket step. */
    class LensStuck : BurstError(R.string.camera_cannot_configure)

    /** Cut short with fewer than two frames: discarded. */
    class CutShort(val why: BurstError) : BurstError(R.string.camera_cut_short) {
        override fun text(context: Context) = context.getString(R.string.camera_cut_short, why.text(context))
    }

    /** Ended by Cancel or the camera stopping: discarded. */
    class Canceled : BurstError(R.string.camera_burst_canceled)

    /** A frame not written; most often the device is full. */
    class FrameNotSaved(private val full: Boolean, private val reason: String) : BurstError(R.string.camera_frame_not_saved) {
        override fun text(context: Context) =
            if (full) context.getString(R.string.camera_device_full) else context.getString(R.string.camera_frame_not_saved, reason)
    }

    /** Asked for while one runs. */
    class Busy : BurstError(R.string.camera_burst_busy)
}

/** What the camera's choices are: kept in the preferences, read once the camera first opens. */
data class CameraChoices(
    val mode: CaptureMode = CaptureMode.SWEEP,
    /** Frames a second for a sweep; 0 is as fast as the camera can. */
    val framesPerSecond: Int = 10,
    val bracketFrames: Int = 10,
    /** Lens travel between bracket frames, 0 closest to 1 farthest. */
    val bracketStep: Float = 0.02f,
    /** A bracket's first focus (0 is closest): the lens rests there in Bracket. */
    val bracketNear: Float = 0f,
    /** Seconds a bracket waits after the shutter for the shake to die; 0 starts at once. */
    val bracketDelay: Int = 2,
    /** RAW where the camera has it, unless chosen otherwise (ADR-162). */
    val format: PhotoFormat = PhotoFormat.RAW,
    val resolution: PhotoResolution = PhotoResolution.TWELVE,
    /** A `LensChoice.id`; empty leaves it to the camera. */
    val lens: String = "",
    val peaking: Boolean = true,
    /** 0.25, 0.5 or 1 of the torch's most. */
    val torchLevel: Float = 1f,
    /** The method a burst is stacked with, as `Method.name`. */
    val method: String = "PYRAMID",
    /** Stack a burst as it is shot, where the method is Pyramid (ADR-176). */
    val liveStack: Boolean = false,
    /** Chosen before the burst, so nothing need be touched while shooting. */
    val liveStackShown: LiveStackShown = LiveStackShown.CORNER,
) {
    /**
     * Nearest first. A step past the farthest is dropped, so a bracket can be
     * shorter than its Frames; the sliders' ranges leave at least two.
     */
    val bracketPositions: List<Float>
        get() = (0 until maxOf(bracketFrames, 2)).map { bracketNear + bracketStep * it }
            .filter { it <= 1.0001f }.map { minOf(1f, it) }

    /** Where the lens rests between bursts: Bracket at its first frame's focus, a sweep at closest focus. */
    val restLens: Float get() = if (mode == CaptureMode.BRACKET) bracketNear else 0f

    /** A burst would be stacked as it is shot. */
    val stacksLive: Boolean get() = liveStack && method == "PYRAMID"

    companion object {
        val BRACKET_COUNTS = listOf(5, 10, 15, 20)
        val DELAYS = listOf(0, 2, 5)
        val TORCH_LEVELS = listOf(0.25f, 0.5f, 1f)
        val BIASES = listOf(-2.0, -1.5, -1.0, -0.5, 0.0, 0.5, 1.0, 1.5, 2.0)
        const val STEP_MIN = 0.0025f
        const val STEP_MAX = 0.05f
        const val NEAR_MAX = 0.9f
    }
}
