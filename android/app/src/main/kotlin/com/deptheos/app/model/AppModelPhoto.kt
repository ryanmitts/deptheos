package com.deptheos.app.model

import android.graphics.Bitmap
import com.deptheos.app.ui.viewer.PanePicture
import kotlinx.coroutines.CompletableDeferred
import uniffi.deptheos_ffi.PictureOf
import uniffi.deptheos_ffi.StackResult

// Stacking's photo: a frame of the working version, or a render, each
// loaded through `AppModel.photoLoads` (a `LatestLoad`), the newest only.

/** A photo asked for, numbered by its load. */
data class PhotoAsk(override val ticket: Ticket, val of: PhotoOf) : LoadRequest

sealed interface PhotoOf {
    data class Frame(val path: String) : PhotoOf
    data class Render(val id: String) : PhotoOf
}

/** What Stacking's photo shows, once its picture has landed. */
sealed interface Photo : LoadMade {
    /** What the viewer draws (ADR-164), let go of with the photo (`AppModel.setPhoto`). */
    val picture: PanePicture

    /** A frame of the working version, before its stack has a render. */
    data class Frame(override val request: Ticket, val path: String, override val picture: PanePicture) : Photo {
        override val loadName get() = "a frame"
    }

    /** A render of the stack, or the result just made. */
    data class Result(
        override val request: Ticket,
        val render: String,
        val result: StackResult,
        override val picture: PanePicture,
    ) : Photo {
        override val loadName get() = "render $render"
    }
}

/** The render on screen, if a render is. */
val AppModel.shownRender: String? get() = (photo.shown as? Photo.Result)?.render

/**
 * While a stack's open has its picture on the way: its thumbnail, a plain
 * bitmap at fit; never once a picture shows.
 */
val AppModel.standIn: Bitmap?
    get() = if (photo.shown == null) ((opening as? Opening.Of)?.target as? Opening.Target.Stack)?.landing?.standIn else null

/**
 * Load `of` into the photo, replacing the load asked before, and return
 * once it has landed, been overtaken or failed. What is shown stays while
 * it loads, where `keeps` lets it.
 */
internal suspend fun AppModel.showPhoto(of: PhotoOf, keeps: (Photo) -> Boolean = { true }): Photo? {
    val asked = PhotoAsk(photoLoads.ticket(), of)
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

/** The working version's first included frame, else its first, or nothing. */
internal suspend fun AppModel.showFirstFrame() {
    val first = rows.firstOrNull { it.included }?.file ?: rows.firstOrNull()?.file
    if (first == null) setPhoto(Latest.None) else showPhoto(PhotoOf.Frame(first))
}

/** `asked`'s picture, made while it is still awaited. */
private suspend fun AppModel.makePhoto(asked: PhotoAsk): Photo? {
    val current = { photo.waits(asked) }
    return when (val of = asked.of) {
        is PhotoOf.Frame -> {
            val pictured = ask { engine, request ->
                engine.framePicture(request, of.path, settings.rawDecoder, displaySide)
            }
            pictured?.let { PanePicture.of(it) }?.let { Photo.Frame(asked.ticket, of.path, it) }
        }
        is PhotoOf.Render -> {
            val result = ask { engine, request -> engine.loadRender(request, of.id) } ?: return null
            val picture = try {
                if (current()) picture(result) else null
            } catch (e: Throwable) {
                result.destroy()
                throw e
            }
            if (picture == null) {
                result.destroy()
                return null
            }
            Photo.Result(asked.ticket, of.id, result, picture)
        }
    }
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

/** A photo made and never shown, or shown no longer: its result and picture go. */
internal fun AppModel.letGo(photo: Photo) {
    if (photo is Photo.Result && !isSaving(photo.result)) photo.result.destroy()
    photo.picture.release()
}
