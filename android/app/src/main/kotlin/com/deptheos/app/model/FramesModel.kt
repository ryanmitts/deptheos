package com.deptheos.app.model

import android.content.res.AssetFileDescriptor
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.system.ErrnoException
import android.system.Os
import androidx.annotation.MainThread
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.deptheos.app.engine.AppLog
import com.deptheos.app.engine.Blocking
import com.deptheos.app.engine.FrameFiles
import com.deptheos.app.engine.ask
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import uniffi.deptheos_ffi.Reach
import uniffi.deptheos_ffi.Request
import uniffi.deptheos_ffi.RootInfo
import uniffi.deptheos_ffi.SplitOfferInfo

private val log = AppLog("files")

/**
 * A frame's thumbnail in the Frames list.
 *
 * Lifecycle: none until its row is in view with its file there, loading
 * (its job), shown or failed (the file's stamp). Changed only by
 * `FramesModel.setThumb`.
 *
 *     (none) ──its row in view, its file there──▶ loading ──read──▶ shown
 *                                                    └──unreadable──▶ failed
 *     failed ──its file changed (`checkFiles`)──▶ (none)
 *     loading, shown ──out of view past the few kept, or memory short──▶ (none), a load canceled
 *     any ──its row gone──▶ (none), a load canceled
 */
sealed interface FrameThumb {
    data class Loading(val job: Job) : FrameThumb
    data class Shown(val bitmap: Bitmap) : FrameThumb
    /** `null` when the file's stamp couldn't be read. */
    data class Failed(val stamp: Long?) : FrameThumb

    val name: String
        get() = when (this) {
            is Loading -> "loading"
            is Shown -> "shown"
            is Failed -> "failed"
        }
}

/** Why a frame of the list can't be read now. */
sealed interface FrameState {
    /** Not where the list says, or its folder's grant is gone: Locate…. */
    data object Missing : FrameState

    /** Its card or drive isn't mounted. */
    data class NotConnected(val place: Place?) : FrameState
}

/** Frames just added to a stack that had frames: offers New Stack Instead in case they are another subject. */
data class AddedToExisting(
    /** "Added 12 frames to canon1.", worded by the engine. */
    val text: String,
    val files: List<String>,
)

/**
 * A folder just added, looked at for several stacks once its frames are
 * in the list (`splitOffer`).
 *
 * Lifecycle: none, looking (its job) or offered. Changed only by
 * `FramesModel.setSplitting`; leaving looking cancels its job.
 *
 *     any ──frames added──▶ looking
 *     looking ──several stacks, its frames still listed──▶ offered
 *     looking ──one stack, not one folder, or it failed──▶ none
 *     offered ──Split into N Stacks (New Batch opens), Dismiss──▶ none
 *     offered ──a frame of it removed, RAW or JPEG, or the decoder changed──▶ none
 *     looking, offered ──a stack or batch, another stack, Remove All Frames──▶ none
 */
sealed interface Splitting {
    data object None : Splitting
    data class Looking(val job: Job) : Splitting
    data class Offered(val of: SplitOfferInfo) : Splitting

    val offer: SplitOfferInfo? get() = (this as? Offered)?.of

    val name: String
        get() = when (this) {
            None -> "none"
            is Looking -> "looking"
            is Offered -> "offered"
        }
}

/**
 * The Frames list's side of the model: each frame's thumbnail and
 * whether it can be read, the folders it is read from, and the roots'
 * access (`FolderAccess`), its frames' mirrors held open while listed
 * (ADR-145, ADR-146). Owned by `AppModel`, on the main thread.
 */
@MainThread
class FramesModel(private val model: AppModel) {
    val access = FolderAccess(model.context, model.scope)

    private val thumbs = mutableStateMapOf<String, FrameThumb>()

    /** The rows drawn, one entry each time a row's thumbnail is. */
    private val inView = mutableListOf<String>()

    /** Rows out of view whose thumbnails are kept, the longest out first: at most `KEPT`. */
    private val left = LinkedHashSet<String>()

    /** The frames the last look found there: the only ones a thumbnail is read of. */
    private var there: Set<String> = emptySet()

    /** The list's frames that can't be read, by path. */
    var unavailable: Map<String, FrameState> by mutableStateOf(emptyMap())
        private set

    /** The roots the list's frames are under, in list order. */
    var listRoots: List<RootInfo> by mutableStateOf(emptyList())
        private set

    var addedToExisting: AddedToExisting? by mutableStateOf(null)

    private val splittingState = mutableStateOf<Splitting>(Splitting.None)
    val splitting: Splitting get() = splittingState.value

    /** The one place `splitting` changes; a look left is canceled. */
    internal fun setSplitting(to: Splitting) {
        val was = splitting
        if (was.name != to.name) stateLog.debug { "splitting: ${was.name} → ${to.name}" }
        splittingState.value = to
        (was as? Splitting.Looking)?.job?.cancel()
    }

    /** The offers for the frames just added end, and the look for one. */
    fun dropAdded() {
        addedToExisting = null
        setSplitting(Splitting.None)
    }

    private val sortingState = mutableStateOf<Sorting>(Sorting.Idle)

    /** The list being put in an order. */
    val sorting: Sorting get() = sortingState.value

    /** The one place `sorting` changes; a sort left is canceled. */
    internal fun setSorting(to: Sorting) {
        val was = sorting
        if (was.name != to.name) stateLog.debug { "list sort: ${was.name} → ${to.name}" }
        sortingState.value = to
        (was as? Sorting.Running)?.job?.cancel()
    }

    /** Numbers reads into the list, so an overtaken one drops (`Adding.Reading`). */
    internal val reads = Tickets()

    private val fileChecks = Tickets()

    /** The list's roots, held until the list is looked at again. */
    private var listLease: Lease = Lease.NONE

    /** Shares to Deptheos, in order, each waiting until the app is free (`receiveShares`). */
    internal val shares = Channel<List<Uri>>(Channel.UNLIMITED)

    fun thumbnail(file: String): Bitmap? = (thumbs[file] as? FrameThumb.Shown)?.bitmap

    /** `file`'s row is drawn: its thumbnail is read. */
    fun thumbnailAppeared(file: String) {
        inView += file
        left -= file
        loadThumbnail(file)
    }

    /** `file`'s row is no longer drawn: its thumbnail is kept while few are. */
    fun thumbnailDisappeared(file: String) {
        inView -= file
        if (file in inView || thumbs[file] == null) return
        left -= file
        left += file
        while (left.size > KEPT) drop(left.first())
    }

    /** Memory is short: only the thumbnails in view stay. */
    fun shedThumbnails() {
        if (left.isEmpty()) return
        log.debug { "shed: ${left.size} frame thumbnails out of view" }
        left.toList().forEach(::drop)
    }

    /** A thumbnail out of view goes; a failed one, which holds nothing, stays failed. */
    private fun drop(file: String) {
        left -= file
        if (thumbs[file] !is FrameThumb.Failed) setThumb(file, null)
    }

    /** The list's missing frames, in order. */
    val missing: List<String> get() = model.rows.map { it.file }.filter { unavailable[it] == FrameState.Missing }

    /** The folder of the first missing frame: what Locate… asks for. */
    val firstMissingFolder: String?
        get() = missing.firstOrNull()?.let { File(it).parent }

    /** Where the list's frames are read in place on a drive ("On SanDisk SD card"). */
    val framesPlace: Place? get() = listRoots.firstNotNullOfOrNull { Place.of(model.context, it.bookmark) }

    /** What the unreachable frames are on, when it is a drive not mounted. */
    val offlinePlace: Place?
        get() = unavailable.values.firstNotNullOfOrNull { (it as? FrameState.NotConnected)?.place }

    /**
     * Look again at which frames of the list are there, their roots held
     * open (`listLease`), then load the thumbnails in view. A frame whose drive isn't
     * mounted is not connected rather than missing.
     */
    fun checkFiles() {
        val check = fileChecks.next()
        val files = model.rows.map { it.file }
        val failed = thumbs.mapNotNull { (file, thumb) -> (thumb as? FrameThumb.Failed)?.let { file to it.stamp } }
        // Rows gone: their loads stop, their thumbnails go.
        thumbs.keys.filter { it !in files }.forEach { setThumb(it, null) }
        left.retainAll(files.toSet())
        model.launch {
            val lease = model.access(files)
            if (!fileChecks.isCurrent(check)) return@launch lease.close()
            listLease.close()
            listLease = lease
            val changed = Blocking.run { failed.filter { (file, stamp) -> stamp(file) != stamp }.map { it.first } }
            val engine = model.engine ?: return@launch
            val answer = try {
                Request().ask { engine.rootsOf(it, files) } to Request().ask { engine.reach(it, files) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error { "the list's frames couldn't be looked at: ${e.message}" }
                return@launch
            }
            if (!fileChecks.isCurrent(check)) return@launch
            val (roots, reach) = answer
            unavailable = files.indices.mapNotNull { index ->
                when (reach[index]) {
                    Reach.THERE -> null
                    Reach.MISSING, Reach.NOT_CONNECTED -> files[index] to state(roots[index], reach[index])
                }
            }.toMap()
            listRoots = roots.filterNotNull().distinctBy { it.root }
            there = files.filter { it !in unavailable }.toSet()
            for (file in changed) if (thumbs[file] is FrameThumb.Failed) setThumb(file, null)
            inView.distinct().forEach(::loadThumbnail)
        }
    }

    /** A frame under a drive not mounted is not connected; under a grant gone, or moved, missing. */
    private fun state(root: RootInfo?, reach: Reach): FrameState {
        val tree = root?.bookmark?.let(TreeBookmark::uri)
        val why = (tree?.let { access.access(it) } as? FolderAccess.Access.Unreachable)?.why
        return if (reach == Reach.NOT_CONNECTED || why == Mirror.Why.NOT_MOUNTED) {
            FrameState.NotConnected(Place.of(model.context, root?.bookmark))
        } else {
            FrameState.Missing
        }
    }

    /**
     * Load `file`'s thumbnail if it has none and the file is there: the
     * platform's decode at a reduced sample size (a RAW's embedded
     * preview), on the background lane, the file opened through
     * `FrameFiles` (ADR-174). A failed one waits for its file to change.
     */
    private fun loadThumbnail(file: String) {
        if (thumbs[file] != null || file !in there) return
        val job = model.launch {
            val read = Blocking.run(urgent = false) {
                val bitmap = readThumbnail(file)
                bitmap to (if (bitmap == null) stamp(file) else null)
            }
            // Its row gone or dropped meanwhile: nothing applied.
            if (!isActive || (thumbs[file] as? FrameThumb.Loading)?.job !== coroutineContext[Job]) {
                read.first?.recycle()
                return@launch
            }
            setThumb(file, read.first?.let { FrameThumb.Shown(it) } ?: FrameThumb.Failed(read.second))
        }
        setThumb(file, FrameThumb.Loading(job))
    }

    /** The only place `thumbs` changes; a load left is canceled. */
    private fun setThumb(file: String, to: FrameThumb?) {
        val was = thumbs[file]
        if (was is FrameThumb.Loading && to !is FrameThumb.Shown && to !is FrameThumb.Failed) was.job.cancel()
        stateLog.debug { "frame thumbnail: ${was?.name ?: "none"} → ${to?.name ?: "none"}" }
        if (to == null) thumbs.remove(file) else thumbs[file] = to
    }

    companion object {
        /** About the list's 36 dp at the densest screens. */
        private const val SIDE = 160

        /** Thumbnails kept out of view, at most: a few screens of rows scrolled back to. */
        private const val KEPT = 32

        private fun readThumbnail(path: String): Bitmap? = try {
            ImageDecoder.decodeBitmap(
                ImageDecoder.createSource { AssetFileDescriptor(FrameFiles.open(path), 0, AssetFileDescriptor.UNKNOWN_LENGTH) },
            ) { decoder, info, _ ->
                val sample = minOf(info.size.width, info.size.height) / SIDE
                if (sample > 1) decoder.setTargetSampleSize(Integer.highestOneBit(sample))
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } catch (e: IOException) {
            null
        } catch (e: RuntimeException) {
            // A decoder's refusal of a file it misreads.
            log.debug { "a frame's thumbnail couldn't be read: ${e.javaClass.simpleName}" }
            null
        }

        /** A frame's size and modification time together, to tell it changed, read as the engine reads them. */
        private fun stamp(path: String): Long? = try {
            FrameFiles.open(path).use { opened ->
                val stat = Os.fstat(opened.fileDescriptor)
                stat.st_size * 31 + stat.st_mtim.tv_sec * 1000 + stat.st_mtim.tv_nsec / 1_000_000
            }
        } catch (e: IOException) {
            null
        } catch (e: ErrnoException) {
            null
        }
    }
}
