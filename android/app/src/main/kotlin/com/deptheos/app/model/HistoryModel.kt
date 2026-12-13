package com.deptheos.app.model

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import android.graphics.Bitmap
import androidx.annotation.MainThread
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.deptheos.app.engine.AppLog
import com.deptheos.app.engine.Blocking
import com.deptheos.app.engine.ask
import com.deptheos.app.engine.toBitmap
import kotlinx.coroutines.CancellationException
import uniffi.deptheos_ffi.DeletedInfo
import uniffi.deptheos_ffi.EngineException
import uniffi.deptheos_ffi.FailureInfo
import uniffi.deptheos_ffi.RenderInfo
import uniffi.deptheos_ffi.Request
import uniffi.deptheos_ffi.ThumbnailAction
import uniffi.deptheos_ffi.ThumbnailPolicy
import uniffi.deptheos_ffi.UnreadableInfo
import uniffi.deptheos_ffi.UnstackedInfo
import uniffi.deptheos_ffi.unstarredOf

private val log = AppLog("app")

/** What a delete took, for the notice and its Undo. */
data class Deletion(val stacks: List<String>, val renders: List<String>, val records: List<DeletedInfo>)

/**
 * The history as the app shows it: every render and failed batch stack,
 * oldest first, the stacks never stacked, Recently Deleted, their
 * thumbnails, and the engine calls that change them. What changes the
 * screen stays with `AppModel`, which owns this.
 */
@MainThread
class HistoryModel(private val app: AppModel) {
    /**
     * Whether the renders and failures here are the engine's.
     *
     * Lifecycle: unread or read. Changed only by `refresh`: unread → read
     * once the engine listed them, and read it stays.
     */
    enum class Read { UNREAD, READ }

    var read by mutableStateOf(Read.UNREAD)
        private set

    private val rendersState = mutableStateOf<List<RenderInfo>>(emptyList())
    val renders: List<RenderInfo> get() = rendersState.value

    /** Batch stacks that failed, oldest first, to load and try again. */
    private val failuresState = mutableStateOf<List<FailureInfo>>(emptyList())
    val failures: List<FailureInfo> get() = failuresState.value

    /** Stacks with frames and no render; not the stack on screen. */
    var unstacked: List<UnstackedInfo> by mutableStateOf(emptyList())
        private set

    /** Recently Deleted, newest first (ADR-140). */
    var deleted: List<DeletedInfo> by mutableStateOf(emptyList())
        private set

    /** Bytes on disk per render, as `refresh` last measured. */
    var sizes: Map<String, ULong> by mutableStateOf(emptyMap())
        private set

    /** What the Library holds but can't list. */
    var unreadable: UnreadableInfo by mutableStateOf(UnreadableInfo(0u, 0uL))
        private set

    /** Counts each change of `renders` and `failures`, for what is derived from them. */
    var revision by mutableIntStateOf(0)
        private set

    /** Render thumbnails, as `ThumbnailPolicy` keeps them (ADR-144). */
    val thumbnails = mutableStateMapOf<String, Bitmap>()

    private val thumbs = ThumbnailPolicy(THUMBNAILS_KEPT.toUInt())

    /** The reads asked at once from several places, each applied only if the newest. */
    private val deletedReads = Tickets()
    private val unstackedReads = Tickets()
    private val sizeReads = Tickets()
    private val unreadableReads = Tickets()

    /** The tiles in view showing a thumbnail, latest last. */
    private val inView = mutableListOf<String>()

    private fun setRenders(to: List<RenderInfo>) {
        rendersState.value = to
        revision++
    }

    private fun setFailures(to: List<FailureInfo>) {
        failuresState.value = to
        revision++
    }

    /** In bytes; `null` until every one is measured. */
    fun sizeBytes(ids: List<String>): ULong? {
        var total = 0uL
        for (id in ids) total += sizes[id] ?: return null
        return total
    }

    /** In bytes. */
    val deletedBytes: ULong get() = deleted.fold(0uL) { sum, item -> sum + item.size }

    /** Keep Only Starred: what it would delete; none when nothing is starred. */
    fun unstarred(stack: String): List<String> = unstarredOf(stack, renders.filter { it.stack == stack })

    /** Read the renders and failures, the stacks never stacked and Recently Deleted; sizes follow. */
    suspend fun refresh() {
        coroutineScope {
            // Start unstacked and deleted alongside renders and failures so the
            // grid paints with everything ready; sizes walk every render's
            // folder and run afterwards.
            val unstackedRead = async { refreshUnstacked() }
            val deletedRead = async { refreshDeleted() }
            // A render saved, starred or deleted during the read makes it stale.
            var listed: Pair<List<RenderInfo>, List<FailureInfo>>?
            do {
                val before = renders to failures
                listed = app.ask { engine, request ->
                    coroutineScope {
                        val renders = async { engine.listRenders(request) }
                        val failures = async { engine.listFailures(request) }
                        renders.await() to failures.await()
                    }
                }
            } while (listed != null && before != (renders to failures))
            unstackedRead.await()
            deletedRead.await()
            if (listed != null) {
                setRenders(listed.first)
                setFailures(listed.second)
                if (read == Read.UNREAD) {
                    read = Read.READ
                    log.debug { "history: read" }
                }
            } else if (read == Read.UNREAD) {
                log.error { "the history could not be read" }
            }
        }
        // Sizes and unreadable walk every render's folder: after the grid's
        // first paint.
        app.scope.launch { measure() }
    }

    suspend fun refreshDeleted() {
        deletedReads.newest { app.ask { engine, request -> engine.deleted(request) } }?.let { deleted = it }
    }

    /** They change whenever another stack goes on screen. */
    suspend fun refreshUnstacked() {
        unstackedReads.newest { app.ask { engine, request -> engine.listUnstacked(request) } }?.let { unstacked = it }
    }

    /** A render just kept by Stack. */
    fun saved(render: RenderInfo) {
        setRenders(renders + render)
        setFailures(failures.filter { it.stack != render.stack })
        unstacked = unstacked.filter { it.stack != render.stack }
        // Its size, so the count line keeps the Library's total.
        app.scope.launch { measure() }
    }

    /** A batch's stack that failed, kept to try again (`AppModelBatch.kt`). */
    fun failureSaved(failure: FailureInfo) {
        setFailures(failures.filter { it.id != failure.id } + failure)
    }

    /** A batch ended: the engine's failures, its stacks not made among them. */
    fun batchEnded(listed: List<FailureInfo>) {
        setFailures(listed)
    }

    private suspend fun measure() = coroutineScope {
        launch { sizeReads.newest { app.ask { engine, request -> engine.renderSizes(request) } }?.let { sizes = it } }
        launch { unreadableReads.newest { app.ask { engine, request -> engine.unreadable(request) } }?.let { unreadable = it } }
    }

    /**
     * Delete whole stacks into Recently Deleted; frames' files are not
     * touched. What went, or `null` when nothing did; a part failure is
     * said, and what went before it is returned for its Undo. A Library
     * write: never canceled.
     */
    suspend fun deleteStacks(stacks: List<String>): Deletion? {
        val asked = stacks.toSet()
        val renderIds = renders.filter { it.stack in asked }.map { it.id }
        val failureIds = failures.filter { it.stack in asked }.map { it.id }
        val went = app.write { engine -> engine.deleteStacks(stacks, renderIds, failureIds) } ?: return null
        went.stopped?.let { app.error = ErrorMessage(null, it) }
        if (went.stacks.isEmpty()) return null
        val going = went.stacks.toSet()
        val wentIds = renders.filter { it.stack in going }.map { it.id }
        apply(thumbs.deleted(wentIds))
        setRenders(renders.filter { it.stack !in going })
        setFailures(failures.filter { it.stack !in going })
        unstacked = unstacked.filter { it.stack !in going }
        refreshDeleted()
        return Deletion(went.stacks, wentIds, went.records)
    }

    /**
     * Delete renders and failures into Recently Deleted (one engine call).
     * What went, with the working version's base now (its stack's newest
     * left if `base` went), or `null` when nothing did; a part failure is
     * said, and what went before it is returned for its Undo. A Library
     * write: never canceled.
     */
    suspend fun delete(ids: List<String>, base: String?): Pair<Deletion, String?>? {
        val deleted = app.write { engine -> engine.deleteRenders(ids, base) } ?: return null
        deleted.stopped?.let { app.error = ErrorMessage(null, it) }
        if (deleted.renders.isEmpty()) return null
        val went = deleted.renders.toSet()
        val failed = failures.map { it.id }.toSet()
        val renderIds = deleted.renders.filter { it !in failed }
        setFailures(failures.filter { it.id !in went })
        setRenders(renders.filter { it.id !in went })
        apply(thumbs.deleted(renderIds))
        refreshDeleted()
        return Deletion(emptyList(), renderIds, deleted.records) to deleted.base
    }

    /** After `AppModel.deleteLibrary`: nothing here until `refresh` lists what stayed. */
    fun libraryDeleted() {
        setRenders(emptyList())
        setFailures(emptyList())
        unstacked = emptyList()
        deleted = emptyList()
        sizes = emptyMap()
        unreadable = UnreadableInfo(0u, 0uL)
        apply(thumbs.cleared())
    }

    /** A blank name goes back to its folder's. */
    suspend fun renameStack(stack: String, name: String) {
        val trimmed = name.trim().ifEmpty { null }
        app.write { engine -> engine.renameStack(stack, trimmed) } ?: return
        refresh()
    }

    suspend fun togglePicked(render: RenderInfo) {
        val picked = !render.picked
        app.write { engine -> engine.setRenderPicked(render.id, picked) } ?: return
        setRenders(renders.map { if (it.id == render.id) it.copy(picked = picked) else it })
    }

    // ------------------------------------------------------------ thumbnails

    fun thumbnailAppeared(id: String) {
        inView += id
        wantInView()
    }

    fun thumbnailDisappeared(id: String) {
        val index = inView.lastIndexOf(id)
        if (index >= 0) inView.removeAt(index)
        wantInView()
    }

    /** Memory is short: keep only the thumbnails in view. */
    fun shedThumbnails() = apply(thumbs.shed())

    /** Render `id`'s thumbnail was drawn again (its paint or adjustments): the one held is read again. */
    fun thumbnailRewritten(id: String) = apply(thumbs.rewritten(id))

    /** Latest shown first. */
    private fun wantInView() {
        apply(thumbs.wanted(inView.asReversed().distinct()))
    }

    private fun apply(actions: List<ThumbnailAction>, read: Pair<String, Bitmap>? = null) {
        for (action in actions) {
            when (action) {
                is ThumbnailAction.Read -> startRead(action.token, action.ids)
                is ThumbnailAction.Keep -> if (read?.first == action.id) thumbnails[action.id] = read.second
                is ThumbnailAction.Drop -> thumbnails.remove(action.id)
            }
        }
    }

    /** Read `ids`' thumbnails in turn, telling the policy as each lands. */
    private fun startRead(token: ULong, ids: List<String>) {
        val engine = app.engine ?: return apply(thumbs.finished(token))
        app.launch {
            // The policy reads again only once told this read finished, however it ends.
            try {
                for (id in ids) {
                    val bitmap = try {
                        val image = Request().ask { engine.renderThumbnail(it, id) }
                        Blocking.run(urgent = false) { image.toBitmap() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: EngineException) {
                        null
                    } catch (e: Throwable) {
                        log.error { "a thumbnail couldn't be read: $e" }
                        null
                    }
                    apply(thumbs.read(token, id, bitmap != null), bitmap?.let { id to it })
                }
            } finally {
                apply(thumbs.finished(token))
            }
        }
    }

    companion object {
        /** One is 512 pixels long, about 0.7 MB decoded: more tiles than any screen shows. */
        const val THUMBNAILS_KEPT = 96
    }
}
