package com.deptheos.app.model

import android.graphics.Bitmap
import com.deptheos.app.ui.viewer.PanePicture
import kotlinx.coroutines.CompletableDeferred
import uniffi.deptheos_ffi.PictureOf
import uniffi.deptheos_ffi.StackResult

// Stacking's photo: the render shown, loaded through `AppModel.photoLoads`
// (a `LatestLoad`), the newest only. What the viewer shows beside it (a
// frame alone, a comparison, the depth map) is `AppModel.viewer`'s.

/** A render asked for, numbered by its load. */
data class PhotoAsk(override val ticket: Ticket, val render: String) : LoadRequest

/** A render of the stack, or the result just made, once its picture has landed. */
data class Photo(
    override val request: Ticket,
    val render: String,
    val result: StackResult,
    /** What the viewer draws (ADR-164), let go of with the photo (`AppModel.setPhoto`). */
    val picture: PanePicture,
    /** `picture` has the render's paint, from the paint session (`PaintModel.photoChanged`). */
    val painted: Boolean = false,
) : LoadMade {
    override val loadName get() = "render $render"
}

/** The render on screen, if a render is. */
val AppModel.shownRender: String? get() = photo.shown?.render

/**
 * While a stack's open has its picture on the way: its thumbnail, a plain
 * bitmap at fit; never once a picture shows.
 */
val AppModel.standIn: Bitmap?
    get() = if (photo.shown == null) ((opening as? Opening.Of)?.target as? Opening.Target.Stack)?.landing?.standIn else null

/**
 * Load render `render` into the photo, replacing the load asked before,
 * and return once it has landed, been overtaken or failed. What is shown
 * stays while it loads, where `keeps` lets it.
 */
internal suspend fun AppModel.showPhoto(render: String, keeps: (Photo) -> Boolean = { true }): Photo? {
    val asked = PhotoAsk(photoLoads.ticket(), render)
    setPhoto(photo.asking(asked, keeps))
    val done = CompletableDeferred<Photo?>()
    photoLoads.load(
        asked,
        latest = { photo },
        set = ::setPhoto,
        release = ::letGo,
        landed = { done.complete(it) },
        ended = { done.complete(null) },
    ) { makePhoto(asked) }
    return done.await()
}

/** No render shown: the working version's first included frame alone, else its first, or nothing. */
internal fun AppModel.showFirstFrame() {
    setPhoto(Latest.None)
    viewer.showFirstFrame()
}

/** `asked`'s picture, made while it is still awaited. */
private suspend fun AppModel.makePhoto(asked: PhotoAsk): Photo? {
    val result = ask { engine, request -> engine.loadRender(request, asked.render) } ?: return null
    val picture = try {
        if (photo.waits(asked)) picture(result) else null
    } catch (e: Throwable) {
        result.destroy()
        throw e
    }
    if (picture == null) {
        result.destroy()
        return null
    }
    return Photo(asked.ticket, asked.render, result, picture)
}

/**
 * `result`'s picture, its base at the screen's size in its color space
 * (`engine/Pictures.kt`) and its tiles for the zoom. The one place a
 * result becomes what Stacking draws.
 */
internal suspend fun AppModel.picture(result: StackResult): PanePicture? {
    val pictured = ask { _, request -> result.picture(request, PictureOf.Display, displaySide) }
    return pictured?.let { PanePicture.of(it) }
}

/**
 * A photo made and never shown, or shown no longer: its picture goes, and
 * its result unless the photo shown now holds it (its picture drawn again
 * by Adjust or swapped for the painted one) or the Export sheet does.
 */
internal fun AppModel.letGo(photo: Photo) {
    val kept = isSaving(photo.result) || isExporting(photo.result) || this.photo.held.any { it.result === photo.result }
    if (!kept) photo.result.destroy()
    photo.picture.release()
}
