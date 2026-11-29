package com.deptheos.app.camera

import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.os.Build
import android.util.Range
import android.util.Rational
import android.util.Size
import com.deptheos.app.engine.AppLog
import kotlin.math.abs
import kotlin.math.roundToInt

private val log = AppLog("camera")

/**
 * One back camera and what follows from it. A camera behind a logical
 * multi-camera is opened through it (`open`) with every stream bound to
 * it (`physical`), so the system never switches lenses mid-burst
 * (ADR-162).
 */
class CameraUnit(
    /** The id `openCamera` takes. */
    val open: String,
    /** The physical camera under `open` every stream is bound to; `null` when `open` is the camera itself. */
    val physical: String?,
    /** The camera's own, the physical one's when bound. */
    val characteristics: CameraCharacteristics,
    val lens: LensChoice,
    /** It is the automatic choice for focusing close, not the main camera. */
    val macro: Boolean,
) {
    /** Closest focus in diopters; 0 is fixed focus. */
    val minFocus: Float = characteristics[CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0f

    /** UNCALIBRATED, APPROXIMATE or CALIBRATED: only the last two are real diopters. */
    val calibration: Int = characteristics[CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION]
        ?: CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED

    private val capabilities = characteristics[CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES]?.toSet().orEmpty()
    private val map = characteristics[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]

    /** The lens can be stepped: it focuses, and focus can be set by hand. */
    val canBracket: Boolean = minFocus > 0 &&
        characteristics[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES]?.contains(CameraMetadata.CONTROL_AF_MODE_OFF) == true

    val canRaw: Boolean = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW in capabilities &&
        !map?.getOutputSizes(ImageFormat.RAW_SENSOR).isNullOrEmpty()

    val canHeic: Boolean = !map?.getOutputSizes(ImageFormat.HEIC).isNullOrEmpty()

    val sensorOrientation: Int = characteristics[CameraCharacteristics.SENSOR_ORIENTATION] ?: 90
    val activeArray: Rect = characteristics[CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE] ?: Rect(0, 0, 4000, 3000)
    val compensationRange: Range<Int> = characteristics[CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE] ?: Range(0, 0)
    val compensationStep: Rational = characteristics[CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP] ?: Rational(1, 3)
    val hasTorch: Boolean = characteristics[CameraCharacteristics.FLASH_INFO_AVAILABLE] == true

    /** The torch's brightness steps; 1 where it has only on. */
    val torchLevels: Int =
        if (Build.VERSION.SDK_INT >= 35) characteristics[CameraCharacteristics.FLASH_TORCH_STRENGTH_MAX_LEVEL] ?: 1 else 1

    /** Whether a frame may come from before its request when asked to (`CONTROL_ENABLE_ZSL`). */
    val zeroShutterLag: Boolean = characteristics.availableCaptureRequestKeys.any {
        it.name == "android.control.enableZsl"
    }

    /** Exposure compensation in EV, as the camera can set it. */
    val biasRange: ClosedFloatingPointRange<Double>
        get() = (compensationRange.lower * compensationStep.toDouble())..(compensationRange.upper * compensationStep.toDouble())

    /** The diopters for a lens position, 0 closest to 1 farthest (infinity). */
    fun diopters(position: Float): Float = minFocus * (1f - position.coerceIn(0f, 1f))

    /** For the status pill: closest focus in millimeters where the lens reports real distances. */
    val minimumFocusMillimeters: Int?
        get() = if (minFocus > 0 && calibration != CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED) {
            (1000f / minFocus).roundToInt()
        } else {
            null
        }

    /** The image format `format` is written from. */
    fun imageFormat(format: PhotoFormat): Int = when (format) {
        PhotoFormat.JPEG -> ImageFormat.JPEG
        PhotoFormat.HEIC -> ImageFormat.HEIC
        PhotoFormat.RAW -> ImageFormat.RAW_SENSOR
    }

    /** RAW and HEIC only where the camera has them; else JPEG. */
    fun offered(format: PhotoFormat): PhotoFormat = when (format) {
        PhotoFormat.RAW -> if (canRaw) format else if (canHeic) PhotoFormat.HEIC else PhotoFormat.JPEG
        PhotoFormat.HEIC -> if (canHeic) format else PhotoFormat.JPEG
        PhotoFormat.JPEG -> format
    }

    /** The formats this camera writes, in the menu's order. */
    val formats: List<PhotoFormat>
        get() = PhotoFormat.entries.filter { offered(it) == it }

    /**
     * 12 MP: the 4:3 size nearest 12 million pixels (any shape if none is
     * 4:3); the largest: the biggest when at least 40 million. RAW is the
     * sensor's readout, one size.
     */
    fun resolutions(format: PhotoFormat): Map<PhotoResolution, Size> {
        val sizes = map?.getOutputSizes(imageFormat(format))?.toList().orEmpty()
        if (sizes.isEmpty()) return emptyMap()
        val pixels = { s: Size -> s.width.toDouble() * s.height }
        if (format == PhotoFormat.RAW) return mapOf(PhotoResolution.TWELVE to sizes.maxBy(pixels))
        val fourThirds = sizes.filter { abs(it.width * 3 - it.height * 4) <= it.height / 50 }.ifEmpty { sizes }
        val result = mutableMapOf(PhotoResolution.TWELVE to fourThirds.minBy { abs(pixels(it) - 12e6) })
        val largest = fourThirds.maxBy(pixels)
        if (pixels(largest) >= 40e6 && largest != result[PhotoResolution.TWELVE]) result[PhotoResolution.LARGEST] = largest
        return result
    }

    /** The preview's and peaking's feed: the photo's shape, at most `PREVIEW_LONG` on its long side. */
    fun previewSize(photo: Size): Size {
        val sizes = map?.getOutputSizes(android.graphics.SurfaceTexture::class.java)?.toList().orEmpty()
        if (sizes.isEmpty()) return Size(1440, 1080)
        val aspect = photo.width.toDouble() / photo.height
        val shaped = sizes.filter { abs(it.width.toDouble() / it.height - aspect) < 0.02 }.ifEmpty { sizes }
        return shaped.filter { maxOf(it.width, it.height) <= PREVIEW_LONG }.maxByOrNull { it.width * it.height }
            ?: shaped.minBy { it.width * it.height }
    }

    /** The fields of view a lens is labeled by: the tangent of the half width over the main's. */
    internal val halfTangent: Double
        get() {
            val width = characteristics[CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE]?.width ?: return 0.0
            val focal = characteristics[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.firstOrNull() ?: return 0.0
            return if (focal > 0) width / 2.0 / focal else 0.0
        }

    /** How wide the picture is at closest focus, in meters; a lens frames smaller the more it is a macro lens. */
    internal val closestField: Double
        get() = if (minFocus > 0 && halfTangent > 0) 2 * halfTangent / minFocus else Double.MAX_VALUE

    /** For the log: no names. */
    fun summary(): String {
        val calibrated = when (calibration) {
            CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_CALIBRATED -> "calibrated"
            CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_APPROXIMATE -> "approximate"
            else -> "uncalibrated"
        }
        val level = characteristics[CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL]
        return "camera ${physical?.let { "$open/$it" } ?: open} ${lens.label}${if (macro) " macro" else ""}: " +
            "closest focus ${"%.2f".format(minFocus)} D ($calibrated), hardware level $level, " +
            "RAW ${if (canRaw) "yes" else "no"}, HEIC ${if (canHeic) "yes" else "no"}, " +
            "zero shutter lag ${if (zeroShutterLag) "yes" else "no"}, sensor at $sensorOrientation°, torch levels $torchLevels"
    }

    companion object {
        /** iOS's video feed is about this; a larger feed slows peaking for nothing. */
        const val PREVIEW_LONG = 1920
    }
}

/** The back cameras, in order of magnification, and the one to use. */
object CameraLenses {
    /** How many numeric ids are tried past the system's list. */
    private const val UNLISTED_IDS = 16

    /** Every back camera that can be bound alone; the main first among those of equal field. */
    fun discover(manager: CameraManager): List<CameraUnit> {
        val ids = try {
            manager.cameraIdList.toList()
        } catch (e: Exception) {
            log.error { "cameras not listed: ${e.message}" }
            return emptyList()
        }
        // Some phones list only the main camera yet open the others by id; numeric ids past the list are tried too.
        val unlisted = (0 until UNLISTED_IDS).map { "$it" }.filter { it !in ids }.filter { id ->
            try {
                manager.getCameraCharacteristics(id)
                true
            } catch (e: Exception) {
                false
            }
        }
        if (unlisted.isNotEmpty()) log.info { "cameras opened past the list: ${unlisted.joinToString()}" }
        val back = (ids + unlisted).mapNotNull { id ->
            val c = characteristics(manager, id) ?: return@mapNotNull null
            if (c[CameraCharacteristics.LENS_FACING] != CameraMetadata.LENS_FACING_BACK) null else id to c
        }
        if (back.isEmpty()) return emptyList()
        // (open, physical, characteristics); a logical camera is opened for its physical ones only.
        val found = mutableListOf<Triple<String, String?, CameraCharacteristics>>()
        for ((id, c) in back) {
            val logical = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA in
                c[CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES]?.toSet().orEmpty()
            if (!logical) {
                found += Triple(id, null, c)
                continue
            }
            for (physical in c.physicalCameraIds) {
                val pc = characteristics(manager, physical) ?: continue
                found += Triple(id, physical, pc)
            }
        }
        // One entry per physical camera: a camera listed alone is opened alone.
        val alone = found.filter { it.second == null }.map { it.first }.toSet()
        val unique = found.filter { it.second == null || it.second !in alone }.distinctBy { it.second ?: it.first }
        if (unique.isEmpty()) return emptyList()
        val tangents = unique.map { halfTangent(it.third) }
        // The main camera: the first listed alone, else the logical one's physical camera nearest its own field.
        val mainIndex = unique.indexOfFirst { it.second == null }.takeIf { it >= 0 } ?: run {
            val logicalTangent = halfTangent(back.first().second)
            tangents.indices.minBy { abs(tangents[it] - logicalTangent) }
        }
        val mainTangent = tangents[mainIndex]
        val magnifications = tangents.map { if (it > 0 && mainTangent > 0) mainTangent / it else 1.0 }
        val drafts = unique.indices.map { i ->
            val (open, physical, c) = unique[i]
            CameraUnit(open, physical, c, LensChoice(physical ?: open, label(if (i == mainIndex) 1.0 else magnifications[i])), false)
        }
        val macro = drafts.filter { it.canBracket }.minByOrNull { it.closestField }
        return drafts.indices.sortedBy { magnifications[it] }.map { i ->
            val d = drafts[i]
            if (d === macro && i != mainIndex) CameraUnit(d.open, d.physical, d.characteristics, d.lens, true) else d
        }
    }

    /** `preferred` if listed, else the macro lens, else the main (1×). */
    fun choose(lenses: List<CameraUnit>, preferred: String?): CameraUnit? =
        lenses.firstOrNull { it.lens.id == preferred } ?: lenses.firstOrNull { it.macro }
            ?: lenses.firstOrNull { it.lens.label == label(1.0) } ?: lenses.firstOrNull()

    /** To a tenth: "0.6×", "1×", "2.5×". */
    fun label(magnification: Double): String {
        val tenths = (magnification * 10).roundToInt()
        return (if (tenths % 10 == 0) "${tenths / 10}" else "${tenths / 10}.${tenths % 10}") + "×"
    }

    private fun halfTangent(c: CameraCharacteristics): Double {
        val width = c[CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE]?.width ?: return 0.0
        val focal = c[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.firstOrNull() ?: return 0.0
        return if (focal > 0) width / 2.0 / focal else 0.0
    }

    private fun characteristics(manager: CameraManager, id: String): CameraCharacteristics? = try {
        manager.getCameraCharacteristics(id)
    } catch (e: Exception) {
        log.error { "camera $id not read: ${e.message}" }
        null
    }
}
