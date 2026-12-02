package com.deptheos.app.ui.viewer

import android.graphics.Canvas
import androidx.annotation.MainThread
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.geometry.Size
import com.deptheos.app.engine.AppLog
import com.deptheos.app.engine.Blocking
import com.deptheos.app.engine.ask
import com.deptheos.app.engine.toBitmap
import com.deptheos.app.ui.tiles.TILE_BATCH
import com.deptheos.app.ui.tiles.TILE_RETRY_AFTER_MS
import com.deptheos.app.ui.tiles.Tile
import com.deptheos.app.ui.tiles.TileDrawer
import com.deptheos.app.ui.tiles.TileKey
import com.deptheos.app.ui.tiles.TileWindow
import com.deptheos.app.ui.tiles.carryUnder
import com.deptheos.app.ui.tiles.levelFor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import uniffi.deptheos_ffi.EngineException
import uniffi.deptheos_ffi.Request
import uniffi.deptheos_ffi.TileAsk
import uniffi.deptheos_ffi.TileFetched

/** Each lifecycle transition, one line. */
private val stateLog = AppLog("state")
private val log = AppLog("viewer")

/**
 * What a `TiledPicture` draws over its base.
 *
 * Lifecycle: base (the base alone), tiling (a level's tiles over the
 * base) or gone (the picture let go of: the base alone, nothing more
 * asked). Held in `PictureTiles.drawing`, changed only by its `update`,
 * `leave` and a fetch finding the picture gone (ADR-164).
 *
 *     base ──zoomed past the base's resolution──▶ tiling(k)
 *     tiling(k) ──zoomed to another level──▶ tiling(j), k's tiles under until j's in view land
 *     tiling(k) ──zoomed out to the base──▶ base
 *     any ──the picture destroyed, or the pane left──▶ gone
 */
sealed interface TiledDrawing {
    data object Base : TiledDrawing
    class Tiling(val level: Int) : TiledDrawing {
        /** In view plus a tile's width around: the range last worked out. */
        var cols = IntRange.EMPTY
        var rows = IntRange.EMPTY
        val wanted = HashSet<TileKey>()
        val tiles = HashMap<TileKey, Tile>()
        /** Levels before, drawn under until every tile wanted has landed. */
        val under = HashMap<TileKey, Tile>()
        /** Newest last: fetched first. */
        val queued = ArrayList<TileKey>()
        var fetching: Fetching? = null
    }
    data object Gone : TiledDrawing

    /** A batch in flight. */
    class Fetching(val keys: List<TileKey>) {
        var job: Job? = null
    }

    val logName: String
        get() = when (this) {
            Base -> "base"
            is Tiling -> "tiling level $level"
            Gone -> "gone"
        }
}

/**
 * One pane's tiles of `pane`, as iOS's `TiledPictureView`: zoomed past the
 * base, the level for the zoom, fetched for the part in view plus a
 * tile's width, a few at a time, nearest the middle first, each applied
 * only while its level is still tiled and it is still wanted. Tiles that
 * leave the view are dropped. Main thread only; `scope` is the pane's, and
 * `leave` cancels what is in flight.
 */
@MainThread
class PictureTiles(private val pane: PanePicture, scope: CoroutineScope) {
    private val jobs = SupervisorJob(scope.coroutineContext[Job])
    private val scope = CoroutineScope(scope.coroutineContext + jobs)

    init {
        live += this
    }

    /** Read in drawing, so a tile landing redraws. */
    val version = mutableIntStateOf(0)

    var drawing: TiledDrawing = TiledDrawing.Base
        private set

    private fun setDrawing(to: TiledDrawing) {
        if (to.logName != drawing.logName) stateLog.debug { "tiles: ${drawing.logName} → ${to.logName}" }
        (drawing as? TiledDrawing.Tiling)?.takeIf { it !== to }?.fetching?.job?.cancel()
        drawing = to
        changed()
    }

    private fun changed() {
        version.intValue++
    }

    /** The pane left: nothing more is fetched. */
    fun leave() {
        live -= this
        jobs.cancel()
        setDrawing(TiledDrawing.Gone)
    }

    /** The older levels drawn under go; what is in view stays. */
    private fun shedUnder() {
        val tiling = drawing as? TiledDrawing.Tiling ?: return
        if (tiling.under.isEmpty()) return
        log.debug { "shed: ${tiling.under.size} under" }
        tiling.under.clear()
        changed()
    }

    /** The picture at `placement` in a pane of `view`. */
    fun update(placement: Placement, view: Size) {
        val current = drawing
        if (current == TiledDrawing.Gone || view.width <= 0f || pane.levels.isEmpty()) return
        val finest = pane.levels[0]
        // Screen pixels per pixel of the finest level.
        val perFinest = placement.scale * pane.size.width / finest.width.toFloat()
        val k = levelFor(perFinest, pane.levels.size)
        if (placement.scale * pane.size.width <= pane.base.width || pane.levels[k].width.toInt() <= pane.base.width) {
            if (current != TiledDrawing.Base) setDrawing(TiledDrawing.Base)
            return
        }
        val tiling = if (current is TiledDrawing.Tiling && current.level == k) {
            current
        } else {
            TiledDrawing.Tiling(k).also { next ->
                // Older levels stay under until this one's land.
                if (current is TiledDrawing.Tiling) carryUnder(current.tiles, current.under, k, next.tiles, next.under)
                setDrawing(next)
            }
        }
        if (updateWanted(tiling, placement, view)) changed()
        fetch(tiling)
    }

    /** Wants the tiles in view plus a tile's width and drops the rest; `true` when that changed. */
    private fun updateWanted(tiling: TiledDrawing.Tiling, placement: Placement, view: Size): Boolean {
        val level = pane.levels[tiling.level]
        val window = TileWindow.of(
            level.width.toFloat(), level.height.toFloat(), level.cols.toInt(), level.rows.toInt(),
            pane.core, pictureSize, placement, view,
        )
        if (window.cols == tiling.cols && window.rows == tiling.rows) return false
        tiling.cols = window.cols
        tiling.rows = window.rows
        tiling.wanted.clear()
        tiling.wanted.addAll(window.keys(tiling.level))
        tiling.tiles.keys.retainAll(tiling.wanted)
        tiling.queued.retainAll(tiling.wanted)
        // A batch none of which is wanted any more is let go of.
        tiling.fetching?.takeIf { f -> f.keys.none { it in tiling.wanted } }?.let {
            it.job?.cancel()
            tiling.fetching = null
        }
        val inFlight = tiling.fetching?.keys.orEmpty()
        val missing = tiling.wanted.filter { it !in tiling.tiles && it !in inFlight && it !in tiling.queued }
        window.queueMiddleOut(tiling.queued, missing)
        dropUnderIfCovered(tiling)
        return true
    }

    private fun dropUnderIfCovered(tiling: TiledDrawing.Tiling) {
        if (tiling.under.isNotEmpty() && tiling.wanted.all { it in tiling.tiles }) tiling.under.clear()
    }

    /** The next batch, unless one is in flight. */
    private fun fetch(tiling: TiledDrawing.Tiling) {
        if (tiling.fetching != null || tiling.queued.isEmpty() || drawing !== tiling) return
        val keys = tiling.queued.takeLast(TILE_BATCH).reversed()
        repeat(keys.size) { tiling.queued.removeAt(tiling.queued.size - 1) }
        // A missing tile stands in with the coarser one; a shown one keeps what it shows.
        val asked = keys.map { TileAsk(it.level.toUInt(), it.tx.toUInt(), it.ty.toUInt(), it !in tiling.tiles) }
        val fetching = TiledDrawing.Fetching(keys)
        tiling.fetching = fetching
        fetching.job = scope.launch {
            val landed = try {
                // Copied out of the engine and made bitmaps off the main thread.
                Blocking.await {
                    Request().ask { pane.picture.tiles(it, asked) }.map { it.toTile() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalStateException) {
                // The picture was destroyed: its holder let go of it.
                if (drawing === tiling) setDrawing(TiledDrawing.Gone)
                return@launch
            } catch (e: EngineException.Canceled) {
                return@launch
            } catch (e: Exception) {
                log.warning { "tiles didn't come: ${e.message}" }
                failed(tiling, fetching)
                return@launch
            }
            landed(tiling, fetching, landed)
        }
    }

    /** Each placed while its level is tiled and it is wanted; then the next batch. */
    private fun landed(tiling: TiledDrawing.Tiling, fetching: TiledDrawing.Fetching, landed: List<Tile?>) {
        if (drawing !== tiling || tiling.fetching !== fetching) return
        tiling.fetching = null
        for ((key, tile) in fetching.keys.zip(landed)) {
            if (tile != null && key in tiling.wanted) tiling.tiles[key] = tile
        }
        dropUnderIfCovered(tiling)
        changed()
        fetch(tiling)
    }

    /** Those still wanted behind the rest, after a pause, so a lasting failure doesn't loop. */
    private fun failed(tiling: TiledDrawing.Tiling, fetching: TiledDrawing.Fetching) {
        if (drawing !== tiling || tiling.fetching !== fetching) return
        val again = fetching.keys.filter { it in tiling.wanted && it !in tiling.tiles && it !in tiling.queued }
        tiling.queued.addAll(0, again)
        scope.launch {
            delay(TILE_RETRY_AFTER_MS)
            if (tiling.fetching === fetching) tiling.fetching = null
            fetch(tiling)
        }
    }

    // ------------------------------------------------------------ drawing

    private val drawer = TileDrawer()
    private val pictureSize: Size get() = Size(pane.size.width.toFloat(), pane.size.height.toFloat())

    /** The base stretched over the picture at `placement`, and the tiles over it. */
    fun draw(canvas: Canvas, placement: Placement, view: Size) {
        // Magnified pixels stay sharp, reduced ones smoothed.
        val filter = pane.size.width * placement.scale < pane.base.width
        drawer.drawWhole(canvas, pane.base, pictureSize, placement, filter)
        val tiling = drawing as? TiledDrawing.Tiling ?: return
        for ((key, tile) in tiling.under) drawTile(canvas, key, tile, placement, view)
        for ((key, tile) in tiling.tiles) drawTile(canvas, key, tile, placement, view)
    }

    private fun drawTile(canvas: Canvas, key: TileKey, tile: Tile, placement: Placement, view: Size) {
        val level = pane.levels[key.level]
        drawer.drawTile(canvas, key, tile, level.width.toInt(), level.height.toInt(), pane.core, pictureSize, placement, view)
    }

    companion object {
        /** Every pane's tiles until it leaves. */
        private val live = LinkedHashSet<PictureTiles>()

        /** Memory is short: each pane lets go of what it keeps but doesn't need to draw. */
        @MainThread
        fun shed() = live.toList().forEach { it.shedUnder() }

        private fun TileFetched.toTile(): Tile? = when (this) {
            is TileFetched.Tile -> image.toBitmap()?.let { Tile(it.apply { prepareToDraw() }, coarser = false) }
            is TileFetched.Coarser -> image.toBitmap()?.let { Tile(it.apply { prepareToDraw() }, coarser = true) }
            TileFetched.Nothing -> null
        }
    }
}
