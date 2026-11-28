package com.deptheos.app.model

import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.widget.Toast
import androidx.annotation.MainThread
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.deptheos.app.R
import com.deptheos.app.engine.Blocking
import com.deptheos.app.engine.ask
import com.deptheos.app.settings.AppPreferences
import com.deptheos.app.settings.exportDate
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.deptheos_ffi.ExportFormat
import uniffi.deptheos_ffi.ExportSpace
import uniffi.deptheos_ffi.Request
import uniffi.deptheos_ffi.SourceKind
import uniffi.deptheos_ffi.StackResult
import uniffi.deptheos_ffi.exportDepthFixed
import uniffi.deptheos_ffi.exportSixteenBit
import uniffi.deptheos_ffi.exportSpaceAvailable
import uniffi.deptheos_ffi.exportSpaceForFormat

// Export: the engine writes a render into the cache's Exports, one folder
// each, and the file goes on to Photos (MediaStore), a document the user
// picks, or the share sheet. The sheet's state is the model's, so an
// export outlasts its activity being made again.

/**
 * What an Export sheet writes: a render's result. `owned` when the sheet
 * loaded it (the Library's Export…) and lets go of it as it closes; else
 * it is Stacking's photo's, and the sheet lets go of it as it closes only
 * if the photo shown no longer holds it.
 */
class ExportTarget(val result: StackResult, val renderId: String, internal val owned: Boolean)

/** Where a written file goes; the test's folder only in an end-to-end run (`E2E.kt`). */
enum class ExportDestination { PHOTOS, SHARE, FILES, TEST_FOLDER }

/** As written: the bits and space the format and stack allow. */
data class ExportOptions(val format: ExportFormat, val quality: Int, val sixteenBit: Boolean, val space: ExportSpace)

/**
 * Export… on a Library tile: its render's result loads, then the sheet
 * shows.
 *
 * Lifecycle: idle or loading (the render's id and its load). Changed only
 * by `ExportModel.exportRender` and the load's end.
 *
 *     idle ──Export…──▶ loading(id) ──loaded──▶ idle, the sheet presented
 *     loading ──failed, the Library left or something presented meanwhile──▶ idle
 *     loading ──Export… on another tile──▶ loading(its id)
 *
 * A load applies only while still asked for, so no sheet turns up late.
 */
sealed interface ExportOpen {
    data object Idle : ExportOpen
    data class Loading(val renderId: String, val job: Job) : ExportOpen

    fun isLoading(id: String): Boolean = this is Loading && renderId == id

    val logName: String
        get() = when (this) {
            Idle -> "idle"
            is Loading -> "loading $renderId"
        }
}

/**
 * Export, for both its ways in (Stacking's bar, a Library tile's menu),
 * and where its files are written: the cache's `Exports`, emptied at
 * launch, since a share target may read a file after the share sheet
 * returns.
 */
@MainThread
class ExportModel internal constructor(private val model: AppModel) {
    private val openState = mutableStateOf<ExportOpen>(ExportOpen.Idle)
    val open: ExportOpen get() = openState.value

    private val folder = File(model.context.cacheDir, "Exports")

    /** The last launch's files, deleted before anything is written. */
    private val swept: Job = model.scope.launch {
        Blocking.run(urgent = false) { folder.deleteRecursively() }
    }

    /** A render is shown, and nothing is stacking, opening or presented. */
    val canExport: Boolean
        get() = model.photo.shown != null && model.running is Running.Idle &&
            model.opening is Opening.None && model.presented is Presented.None

    /** Stacking's Export…: the sheet for the render shown, its sheet closed first. */
    fun exportShown() {
        val shown = model.photo.shown ?: return
        if (!canExport) return
        model.setPanel(Panel.Closed)
        present(ExportTarget(shown.result, shown.render, owned = false))
    }

    /** A Library tile's Export…: render `id` loads, then its sheet shows. */
    fun exportRender(id: String) {
        if (model.presented !is Presented.None) return
        (open as? ExportOpen.Loading)?.job?.cancel()
        val job = model.scope.launch(start = CoroutineStart.LAZY) {
            val result = model.ask { engine, request -> engine.loadRenderPixels(request, id) }
            val asked = open as? ExportOpen.Loading
            if (asked?.job !== coroutineContext[Job]) {
                result?.destroy()
                return@launch
            }
            setOpen(ExportOpen.Idle)
            if (result == null) return@launch
            if (model.screen != Screen.Library || model.presented !is Presented.None) {
                result.destroy()
                return@launch
            }
            present(ExportTarget(result, id, owned = true))
        }
        setOpen(ExportOpen.Loading(id, job))
        job.start()
    }

    private fun present(target: ExportTarget) {
        model.present(Presented.Export(ExportSheetModel(model, this, target)))
    }

    /** `sheet` closed: Close, Back, dragged down, or its file sent. */
    fun close(sheet: ExportSheetModel) {
        model.dismiss(Presented.Export(sheet))
        sheet.closed()
    }

    /**
     * `target` written with `options` into a folder of its own, named by
     * the preferences' pattern; `null` on failure, which is shown. A
     * canceled write leaves nothing.
     */
    internal suspend fun write(target: ExportTarget, options: ExportOptions): File? {
        swept.join()
        val render = model.history.renders.firstOrNull { it.id == target.renderId }
        val preferences = model.preferences.export.copy(
            jpegQuality = options.quality.coerceIn(0, 255).toUByte(),
            sixteenBit = options.sixteenBit,
            space = options.space,
        )
        val name = target.result.exportFileStem(
            preferences.fileNamePattern, render?.let { model.named(it.stackName) } ?: "", render?.number, exportDate(),
        )
        val directory = File(folder, UUID.randomUUID().toString())
        return try {
            Blocking.run { if (!directory.mkdirs()) throw IOException("the export's folder couldn't be made") }
            // Lasting: it goes on while the app is in the background.
            // With the render's paint (`PaintModel.export`).
            val path = Request.lasting().ask {
                model.paint.export(it, target.result, target.renderId, directory.path, name, options.format, preferences)
            }
            appLog.info { "exported render ${target.renderId} as ${options.format}" }
            File(path)
        } catch (e: Throwable) {
            withContext(NonCancellable) { Blocking.run { directory.deleteRecursively() } }
            if (e is CancellationException) throw e
            model.report(e)
            null
        }
    }

    /** A written file and its folder, no longer wanted. */
    internal fun discard(file: File) {
        model.scope.launch { Blocking.run(urgent = false) { file.parentFile?.deleteRecursively() } }
    }

    /** Into Pictures/Deptheos, hidden from other apps until whole; no permission needed (API 29 and up). */
    internal suspend fun saveToPhotos(file: File, format: ExportFormat) = Blocking.run {
        val resolver = model.context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, file.name)
            put(MediaStore.Images.Media.MIME_TYPE, mimeType(format))
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Deptheos")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values) ?: throw IOException("Photos didn't take the file")
        try {
            val to = resolver.openOutputStream(uri) ?: throw IOException("Photos didn't take the file")
            to.use { out -> file.inputStream().use { it.copyTo(out) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    /** Into the document the user picked; a failed copy deletes it. */
    internal suspend fun saveToDocument(file: File, uri: Uri) = Blocking.run {
        val resolver = model.context.contentResolver
        try {
            val to = resolver.openOutputStream(uri, "wt") ?: throw IOException("the place picked can't be written")
            to.use { out -> file.inputStream().use { it.copyTo(out) } }
        } catch (e: Exception) {
            try {
                DocumentsContract.deleteDocument(resolver, uri)
            } catch (_: Exception) {
                // The provider keeps it; nothing more to do.
            }
            throw e
        }
    }

    internal fun savedToPhotos() {
        Toast.makeText(model.context, R.string.export_saved_to_photos, Toast.LENGTH_SHORT).show()
    }

    private fun setOpen(to: ExportOpen) {
        stateLog.debug { "library export: ${open.logName} → ${to.logName}" }
        openState.value = to
    }

    companion object {
        fun mimeType(format: ExportFormat): String = when (format) {
            ExportFormat.JPEG -> "image/jpeg"
            ExportFormat.PNG -> "image/png"
            ExportFormat.TIFF -> "image/tiff"
            ExportFormat.DNG -> "image/x-adobe-dng"
        }
    }
}

/**
 * One Export sheet, from Export… until it closes: the choices, started
 * from the preferences and kept as they change, and the file for them.
 * Each destination writes the file if there is none, then sends it.
 *
 * Lifecycle: idle, writing (options, destination, the write), written
 * (file, options), handing (file, options, share or files: for the window
 * to show the system's sheet), away (the system's sheet up), copying
 * (file, options, photos or files, the copy) or closed. Held in `send`,
 * changed only by `send(to)`, the writes and copies it starts, `handed`,
 * `noAppTook`, `shareReturned`, `documentPicked`, an option changed and
 * `closed`.
 *
 *     idle ──a destination──▶ writing ──written──▶ copying(photos), or handing(share, files)
 *     writing ──failed, or an option changed──▶ idle
 *     written ──a destination──▶ copying(photos), or handing(share, files)
 *     written ──an option changed──▶ idle, the file deleted
 *     handing ──the system's sheet shown──▶ away
 *     handing ──no app to show it──▶ written
 *     away(share) ──the share sheet returned──▶ written, the file kept until the next launch
 *     away(files) ──a document picked──▶ copying(files)
 *     away(files) ──none picked──▶ written
 *     copying ──copied──▶ closed, the sheet gone
 *     copying ──failed──▶ written
 *     any ──the sheet closed──▶ closed, a write stopped and the file deleted unless shared
 */
@MainThread
class ExportSheetModel internal constructor(
    private val model: AppModel,
    private val exports: ExportModel,
    val target: ExportTarget,
) {
    sealed interface Send {
        data object Idle : Send
        data class Writing(val options: ExportOptions, override val destination: ExportDestination, val job: Job) : Send
        data class Written(val file: File, val options: ExportOptions) : Send
        data class Handing(val file: File, val options: ExportOptions, override val destination: ExportDestination) : Send
        data class Away(val file: File, val options: ExportOptions, override val destination: ExportDestination) : Send
        data class Copying(val file: File, val options: ExportOptions, override val destination: ExportDestination, val job: Job) : Send
        data object Closed : Send

        /** The destination being written or sent to, which turns its row's icon to a spinner. */
        val destination: ExportDestination? get() = null

        val logName: String
            get() = when (this) {
                Idle -> "idle"
                is Writing -> "writing for $destination"
                is Written -> "written"
                is Handing -> "handing to $destination"
                is Away -> "away at $destination"
                is Copying -> "copying to $destination"
                Closed -> "closed"
            }
    }

    private val result = target.result
    private val preferences = model.preferences

    /** In the order offered. */
    val formats: List<ExportFormat> = result.exportFormats()

    /** For the format remembered: RAW and DNG stacks can export DNG. */
    private val kind = if (ExportFormat.DNG in formats) AppPreferences.ExportKind.DNG else AppPreferences.ExportKind.STANDARD

    /** The format used last for this kind of stack; the first time, DNG for a RAW stack (it keeps linear data), else JPEG. */
    var format by mutableStateOf(
        preferences.lastFormat(kind)?.takeIf { it in formats } ?: if (ExportFormat.DNG in formats) ExportFormat.DNG else ExportFormat.JPEG,
    )
        private set
    var quality by mutableIntStateOf(preferences.export.jpegQuality.toInt())
        private set
    var sixteenBit by mutableStateOf(preferences.export.sixteenBit)
        private set
    /** An adjusted camera RAW render's; the last choice. */
    var space by mutableStateOf(preferences.export.space)
        private set
    /** Whether the render has adjustments set: `null` until read. */
    var adjusted by mutableStateOf<Boolean?>(null)
        private set

    private val sendState = mutableStateOf<Send>(Send.Idle)
    val send: Send get() = sendState.value

    /** Files handed to a share target, which may read them after the share sheet returns; the launch's sweep deletes them. */
    private val shared = mutableSetOf<File>()

    /** The sheet is for this result alone: closing it cancels the read. */
    private val adjustedRead: Job = model.scope.launch {
        val read = model.ask { _, request -> result.exportAdjusted(request) } ?: return@launch
        if (send != Send.Closed) changing { adjusted = read }
    }

    // ------------------------------------------------------------ what the choices allow

    /** 16 bits can be written: the stack has them, or it is adjusted. */
    private val hasSixteen: Boolean get() = result.hasSixteenBit() || adjusted == true

    /** An adjusted camera RAW render's JPEG, PNG or TIFF picks its space. */
    val offersSpaces: Boolean get() = result.exportOffersSpaces(format, adjusted == true)

    val spaces: List<ExportSpace> get() = ExportSpace.entries.filter { exportSpaceAvailable(it, format, hasSixteen) }

    /** The space written: ProPhoto only at 16 bits, else Adobe RGB. */
    val spaceWritten: ExportSpace get() = exportSpaceForFormat(space, format, hasSixteen)

    /** ProPhoto holds the depth at 16 bits. */
    private val prophoto: Boolean get() = offersSpaces && spaceWritten == ExportSpace.PRO_PHOTO

    val depthFixed: Boolean get() = exportDepthFixed(format, hasSixteen) || prophoto

    val sixteenWritten: Boolean get() = exportSixteenBit(format, sixteenBit || prophoto, hasSixteen)

    val options: ExportOptions get() = ExportOptions(format, quality, sixteenWritten, spaceWritten)

    // ------------------------------------------------------------ the choices, kept as they change

    fun pickFormat(to: ExportFormat) = changing {
        format = to
        preferences.remember(to, kind)
    }

    /** A change here is kept as the preference, as on the desktop. */
    fun pickQuality(to: Int) = changing {
        quality = to
        preferences.setExport(preferences.export.copy(jpegQuality = to.coerceIn(0, 255).toUByte()))
    }

    fun pickSixteenBit(to: Boolean) = changing {
        sixteenBit = to
        // Only where it's a choice: a result without 16 bits shows it off.
        if (!depthFixed) preferences.setExport(preferences.export.copy(sixteenBit = to))
    }

    fun pickSpace(to: ExportSpace) = changing {
        space = to
        preferences.setExport(preferences.export.copy(space = to))
    }

    /** `change`, then the file goes if it is no longer the one the options ask for. */
    private fun changing(change: () -> Unit) {
        val before = options
        change()
        if (options == before) return
        when (val now = send) {
            is Send.Written -> {
                discard(now.file)
                set(Send.Idle)
            }
            is Send.Writing -> {
                set(Send.Idle)
                now.job.cancel()
            }
            else -> Unit
        }
    }

    // ------------------------------------------------------------ sending

    /** A destination's row: the file, written first if there is none, goes there. */
    fun send(to: ExportDestination) {
        when (val now = send) {
            Send.Idle -> write(to)
            is Send.Written -> handOn(now.file, now.options, to)
            else -> Unit
        }
    }

    private fun write(to: ExportDestination) {
        val asked = options
        val job = model.scope.launch(start = CoroutineStart.LAZY) {
            val file = exports.write(target, asked)
            val now = send
            if (now !is Send.Writing || now.job !== coroutineContext[Job]) {
                file?.let(exports::discard)
                return@launch
            }
            if (file == null) set(Send.Idle) else handOn(file, asked, to)
        }
        set(Send.Writing(asked, to, job))
        job.start()
    }

    private fun handOn(file: File, options: ExportOptions, to: ExportDestination) {
        when (to) {
            ExportDestination.PHOTOS -> copy(file, options, to) { exports.saveToPhotos(file, options.format) }
            ExportDestination.SHARE, ExportDestination.FILES -> set(Send.Handing(file, options, to))
            ExportDestination.TEST_FOLDER -> {
                // The frame painted from, while Retouch has the render open.
                val paintedFrom = model.paint.takeIf { it.painted }?.status?.paintedFrom
                    ?.filterIsInstance<SourceKind.Frame>()?.map { it.path }?.sorted()?.firstOrNull()?.let { File(it).name }
                val bits = if (options.sixteenBit) 16 else 8
                copy(file, options, to) { Blocking.run { E2E.keep(file, options.format, bits, paintedFrom) } }
            }
        }
    }

    /** The window shows the system's sheet for `handing`. */
    fun handed(handing: Send.Handing) {
        if (send != handing) return
        if (handing.destination == ExportDestination.SHARE) shared += handing.file
        set(Send.Away(handing.file, handing.options, handing.destination))
    }

    /** No app could show the system's sheet for `handing`: said, and the file kept for another destination. */
    fun noAppTook(handing: Send.Handing) {
        if (send != handing) return
        model.error = ErrorMessage(null, model.string(R.string.export_no_app))
        set(Send.Written(handing.file, handing.options))
    }

    /** The share sheet closed, shared or not. */
    fun shareReturned() {
        val now = send as? Send.Away ?: return
        if (now.destination == ExportDestination.SHARE) set(Send.Written(now.file, now.options))
    }

    /** The document picker closed: where to write, or `null`. */
    fun documentPicked(uri: Uri?) {
        val now = send as? Send.Away ?: return
        if (now.destination != ExportDestination.FILES) return
        if (uri == null) {
            set(Send.Written(now.file, now.options))
            return
        }
        copy(now.file, now.options, ExportDestination.FILES) { exports.saveToDocument(now.file, uri) }
    }

    /** `file` copied on by `work`; done, the sheet closes, as on iOS. */
    private fun copy(file: File, options: ExportOptions, to: ExportDestination, work: suspend () -> Unit) {
        val job = model.scope.launch(start = CoroutineStart.LAZY) {
            val copied = try {
                work()
                true
            } catch (e: Exception) {
                appLog.error { "the export couldn't be copied to $to: ${e.message}" }
                val why = if (to == ExportDestination.PHOTOS) R.string.export_photos_failed else R.string.export_files_failed
                model.error = ErrorMessage(null, model.string(why))
                false
            }
            val now = send
            if (copied && to == ExportDestination.PHOTOS) exports.savedToPhotos()
            when {
                now is Send.Copying && now.job === coroutineContext[Job] ->
                    if (copied) {
                        discard(file)
                        exports.close(this@ExportSheetModel)
                    } else {
                        set(Send.Written(file, options))
                    }
                // Closed meanwhile: the file is done with.
                else -> discard(file)
            }
        }
        set(Send.Copying(file, options, to, job))
        job.start()
    }

    /** Closed (`ExportModel.close`): a write stops, the file goes, and a result the sheet loaded is let go of. */
    internal fun closed() {
        val was = send
        if (was == Send.Closed) return
        set(Send.Closed)
        adjustedRead.cancel()
        when (was) {
            is Send.Writing -> was.job.cancel()
            is Send.Written -> discard(was.file)
            is Send.Handing -> discard(was.file)
            is Send.Away -> discard(was.file)
            // The copy ends on its own, then deletes the file.
            is Send.Copying, Send.Idle, Send.Closed -> Unit
        }
        // Stacking's photo may have moved on while the sheet was open (Adjust's close reads the render again).
        val held = !target.owned && (model.photo.held.any { it.result === target.result } || model.isSaving(target.result))
        if (!held) target.result.destroy()
    }

    private fun discard(file: File) {
        if (file !in shared) exports.discard(file)
    }

    private fun set(to: Send) {
        stateLog.debug { "export sheet: ${send.logName} → ${to.logName}" }
        sendState.value = to
    }
}
