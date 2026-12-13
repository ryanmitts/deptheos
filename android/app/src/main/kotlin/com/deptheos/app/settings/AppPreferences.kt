package com.deptheos.app.settings

import androidx.annotation.MainThread
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.deptheos.app.engine.AppLog
import com.deptheos.app.engine.Blocking
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import uniffi.deptheos_ffi.AlignmentPreferences
import uniffi.deptheos_ffi.CropPreferences
import uniffi.deptheos_ffi.ExportFormat
import uniffi.deptheos_ffi.ExportPreferences
import uniffi.deptheos_ffi.ExportSpace
import uniffi.deptheos_ffi.SharedPreferences
import uniffi.deptheos_ffi.StackingPreferences
import uniffi.deptheos_ffi.TiffCompression
import uniffi.deptheos_ffi.cropGuideFromKey
import uniffi.deptheos_ffi.cropGuideKey
import uniffi.deptheos_ffi.defaultPreferences
import uniffi.deptheos_ffi.sanitizedPreferences

private val log = AppLog("settings")

/**
 * The preferences Android shares with the desktop and iOS (ADR-150):
 * exports, Grid search and the Crop tool's guide, and the phones' Faster
 * stacking, with the engine's defaults, ranges and words;
 * and the app's own, the Export sheet's format per kind of stack. Kept in
 * DataStore under iOS's keys, read once at launch (`load`), clamped as
 * read (`sanitizedPreferences`), and written on the background lane, the
 * newest value only.
 */
@MainThread
class AppPreferences(file: File) {
    /** The kinds of stack the Export sheet remembers a format for. */
    enum class ExportKind(val stored: String) {
        /** JPEG, PNG and TIFF frames. */
        STANDARD("standard"),
        /** RAW and DNG frames: DNG too. */
        DNG("dng"),
    }

    private data class Stored(val shared: SharedPreferences, val formats: Map<ExportKind, ExportFormat>)

    private val store = PreferenceStore<Stored>(log, "preferences", ::write) { file }
    private var stored by mutableStateOf(Stored(defaultPreferences(), emptyMap()))

    /** The shared preferences now, the defaults until `load`. */
    val shared: SharedPreferences get() = stored.shared
    val export: ExportPreferences get() = stored.shared.export
    val alignment: AlignmentPreferences get() = stored.shared.alignment
    val crop: CropPreferences get() = stored.shared.crop
    val stacking: StackingPreferences get() = stored.shared.stacking

    /** Read what is stored, once at launch, before a stack or export needs it. */
    suspend fun load() {
        store.read()?.let { stored = read(it) }
    }

    fun setExport(export: ExportPreferences) {
        if (export != this.export) save(stored.copy(shared = shared.copy(export = export)))
    }

    fun setAlignment(alignment: AlignmentPreferences) {
        if (alignment != this.alignment) save(stored.copy(shared = shared.copy(alignment = alignment)))
    }

    fun setCrop(crop: CropPreferences) {
        if (crop != this.crop) save(stored.copy(shared = shared.copy(crop = crop)))
    }

    fun setStacking(stacking: StackingPreferences) {
        if (stacking != this.stacking) save(stored.copy(shared = shared.copy(stacking = stacking)))
    }

    fun lastFormat(kind: ExportKind): ExportFormat? = stored.formats[kind]

    fun remember(format: ExportFormat, kind: ExportKind) {
        if (stored.formats[kind] != format) save(stored.copy(formats = stored.formats + (kind to format)))
    }

    private fun save(next: Stored) {
        stored = next
        store.save(next)
    }

    private object Key {
        val fileName = stringPreferencesKey("ExportFileName")
        val jpegQuality = intPreferencesKey("ExportJpegQuality")
        val sixteenBit = booleanPreferencesKey("ExportSixteenBit")
        val tiffCompression = stringPreferencesKey("ExportTiffCompression")
        val space = stringPreferencesKey("ExportSpace")
        val gridHorizontal = floatPreferencesKey("GridHorizontalPercent")
        val gridVertical = floatPreferencesKey("GridVerticalPercent")
        val gridRotation = floatPreferencesKey("GridRotationDegrees")
        val gridMagnification = floatPreferencesKey("GridMagnificationPercent")
        val exposureCompensation = booleanPreferencesKey("ExposureCompensation")
        val cropGuide = stringPreferencesKey("CropGuide")
        val fasterStacking = booleanPreferencesKey("FasterStacking")

        fun format(kind: ExportKind) = stringPreferencesKey("ExportFormat-${kind.stored}")
    }

    /** What is stored, over the defaults, in its ranges. */
    private fun read(from: Preferences): Stored {
        val defaults = defaultPreferences()
        val export = defaults.export.let { d ->
            d.copy(
                fileNamePattern = from[Key.fileName] ?: d.fileNamePattern,
                // Clamped below; a stored value can be anything.
                jpegQuality = from[Key.jpegQuality]?.coerceIn(0, 255)?.toUByte() ?: d.jpegQuality,
                sixteenBit = from[Key.sixteenBit] ?: d.sixteenBit,
                tiffCompression = from[Key.tiffCompression]?.let(::tiffCompression) ?: d.tiffCompression,
                space = from[Key.space]?.let(::exportSpace) ?: d.space,
            )
        }
        val alignment = defaults.alignment.let { d ->
            d.copy(
                gridHorizontalPct = from[Key.gridHorizontal] ?: d.gridHorizontalPct,
                gridVerticalPct = from[Key.gridVertical] ?: d.gridVerticalPct,
                gridRotationDeg = from[Key.gridRotation] ?: d.gridRotationDeg,
                gridMagnificationPct = from[Key.gridMagnification] ?: d.gridMagnificationPct,
                exposureCompensation = from[Key.exposureCompensation] ?: d.exposureCompensation,
            )
        }
        val formats = ExportKind.entries.mapNotNull { kind ->
            from[Key.format(kind)]?.let(::exportFormat)?.let { kind to it }
        }.toMap()
        val crop = CropPreferences(from[Key.cropGuide]?.let(::cropGuideFromKey) ?: defaults.crop.guide)
        val stacking = StackingPreferences(from[Key.fasterStacking] ?: defaults.stacking.fasterStacking)
        return Stored(sanitizedPreferences(SharedPreferences(export, alignment, crop, stacking)), formats)
    }

    private fun write(to: MutablePreferences, from: Stored) {
        val export = from.shared.export
        val alignment = from.shared.alignment
        to[Key.fileName] = export.fileNamePattern
        to[Key.jpegQuality] = export.jpegQuality.toInt()
        to[Key.sixteenBit] = export.sixteenBit
        to[Key.tiffCompression] = export.tiffCompression.stored
        to[Key.space] = export.space.stored
        to[Key.gridHorizontal] = alignment.gridHorizontalPct
        to[Key.gridVertical] = alignment.gridVerticalPct
        to[Key.gridRotation] = alignment.gridRotationDeg
        to[Key.gridMagnification] = alignment.gridMagnificationPct
        to[Key.exposureCompensation] = alignment.exposureCompensation
        to[Key.cropGuide] = cropGuideKey(from.shared.crop.guide)
        to[Key.fasterStacking] = from.shared.stacking.fasterStacking
        from.formats.forEach { (kind, format) -> to[Key.format(kind)] = format.stored }
    }
}

/**
 * A DataStore read whole and written on the background lane, the newest
 * value only. `what` names it in the log.
 */
@MainThread
class PreferenceStore<T : Any>(
    private val log: AppLog,
    private val what: String,
    private val write: (MutablePreferences, T) -> Unit,
    file: () -> File,
) {
    private val scope = Blocking.backgroundScope()
    private val store = PreferenceDataStoreFactory.create(scope = scope, produceFile = file)
    private val pending = Channel<T>(Channel.CONFLATED)

    init {
        scope.launch {
            for (next in pending) {
                try {
                    store.edit { write(it, next) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.error { "$what not written: ${e.message}" }
                }
            }
        }
    }

    /** What is stored, or null, logged, when it can't be read. */
    suspend fun read(): Preferences? = try {
        store.data.first()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.error { "$what not read, the defaults used: ${e.message}" }
        null
    }

    fun save(value: T) {
        pending.trySend(value)
    }
}

// What is stored for each choice, iOS's and the desktop's: never changes.

val ExportFormat.stored: String
    get() = when (this) {
        ExportFormat.JPEG -> "jpeg"
        ExportFormat.PNG -> "png"
        ExportFormat.TIFF -> "tiff"
        ExportFormat.DNG -> "dng"
    }

fun exportFormat(stored: String): ExportFormat? = ExportFormat.entries.firstOrNull { it.stored == stored }

val TiffCompression.stored: String
    get() = when (this) {
        TiffCompression.NONE -> "none"
        TiffCompression.LZW -> "lzw"
        TiffCompression.ZIP -> "zip"
    }

fun tiffCompression(stored: String): TiffCompression? = TiffCompression.entries.firstOrNull { it.stored == stored }

val ExportSpace.stored: String
    get() = when (this) {
        ExportSpace.SRGB -> "srgb"
        ExportSpace.DISPLAY_P3 -> "display_p3"
        ExportSpace.ADOBE_RGB -> "adobe_rgb"
        ExportSpace.PRO_PHOTO -> "pro_photo"
    }

fun exportSpace(stored: String): ExportSpace? = ExportSpace.entries.firstOrNull { it.stored == stored }
