package com.deptheos.app.ui.viewer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import androidx.annotation.MainThread
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.geometry.Size
import com.deptheos.app.engine.AppLog
import com.deptheos.app.engine.Blocking
import com.deptheos.app.engine.ask
import com.deptheos.app.engine.toBitmap
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.log2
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

/** A tile of one level of a picture. */
data class TileKey(val level: Int, val tx: Int, val ty: Int)

/** A tile as it landed: its own, or a quarter of the one a level coarser until it is in. */
class Tile(val bitmap: Bitmap, val coarser: Boolean)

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
        val k = levelFor(perFinest)
        if (placement.scale * pane.size.width <= pane.base.width || pane.levels[k].width.toInt() <= pane.base.width) {
            if (current != TiledDrawing.Base) setDrawing(TiledDrawing.Base)
            return
        }
        val tiling = if (current is TiledDrawing.Tiling && current.level == k) {
            current
        } else {
            TiledDrawing.Tiling(k).also { next ->
                if (current is TiledDrawing.Tiling) keepUnder(current, next)
                setDrawing(next)
            }
        }
        if (updateWanted(tiling, placement, view)) changed()
        fetch(tiling)
    }

    /**
     * What `from` drew stays under `to` until `to`'s tiles land; its own
     * level's tiles from before are `to`'s at once. Older levels are kept
     * only while few.
     */
    private fun keepUnder(from: TiledDrawing.Tiling, to: TiledDrawing.Tiling) {
        val kept = if (from.under.size + from.tiles.size <= MAX_UNDER) from.under + from.tiles else from.tiles
        for ((key, tile) in kept) {
            if (key.level == to.level && !tile.coarser) to.tiles[key] = tile else to.under[key] = tile
        }
    }

    /** The coarsest level still reduced on screen, so a screen pixel averages at most 2×2. */
    private fun levelFor(perFinest: Float): Int {
        if (perFinest >= 1f) return 0
        return floor(log2(1f / perFinest)).toInt().coerceIn(0, pane.levels.size - 1)
    }

    /** Wants the tiles in view plus a tile's width and drops the rest; `true` when that changed. */
    private fun updateWanted(tiling: TiledDrawing.Tiling, placement: Placement, view: Size): Boolean {
        val level = pane.levels[tiling.level]
        val (lw, lh) = level.width.toFloat() to level.height.toFloat()
        // Level pixels per screen pixel.
        val px = lw / pane.size.width / placement.scale
        val py = lh / pane.size.height / placement.scale
        val core = pane.core.toFloat()
        val x0 = (-placement.left * px - core).coerceIn(0f, lw)
        val x1 = ((view.width - placement.left) * px + core).coerceIn(0f, lw)
        val y0 = (-placement.top * py - core).coerceIn(0f, lh)
        val y1 = ((view.height - placement.top) * py + core).coerceIn(0f, lh)
        val range = { lo: Float, hi: Float, count: Int ->
            if (hi <= lo) IntRange.EMPTY else floor(lo / core).toInt()..(ceil(hi / core).toInt() - 1).coerceIn(0, count - 1)
        }
        val cols = range(x0, x1, level.cols.toInt())
        val rows = range(y0, y1, level.rows.toInt())
        if (cols == tiling.cols && rows == tiling.rows) return false
        tiling.cols = cols
        tiling.rows = rows
        tiling.wanted.clear()
        for (ty in rows) for (tx in cols) tiling.wanted.add(TileKey(tiling.level, tx, ty))
        tiling.tiles.keys.retainAll(tiling.wanted)
        tiling.queued.retainAll(tiling.wanted)
        // A batch none of which is wanted any more is let go of.
        tiling.fetching?.takeIf { f -> f.keys.none { it in tiling.wanted } }?.let {
            it.job?.cancel()
            tiling.fetching = null
        }
        val inFlight = tiling.fetching?.keys.orEmpty()
        val midX = (view.width / 2 - placement.left) * px / core
        val midY = (view.height / 2 - placement.top) * py / core
        val distance = { key: TileKey -> hypot(key.tx + 0.5f - midX, key.ty + 0.5f - midY) }
        val missing = tiling.wanted.filter { it !in tiling.tiles && it !in inFlight && it !in tiling.queued }
        tiling.queued.addAll(missing)
        tiling.queued.sortByDescending(distance)
        dropUnderIfCovered(tiling)
        return true
    }

    private fun dropUnderIfCovered(tiling: TiledDrawing.Tiling) {
        if (tiling.under.isNotEmpty() && tiling.wanted.all { it in tiling.tiles }) tiling.under.clear()
    }

    /** The next batch, unless one is in flight. */
    private fun fetch(tiling: TiledDrawing.Tiling) {
        if (tiling.fetching != null || tiling.queued.isEmpty() || drawing !== tiling) return
        val keys = tiling.queued.takeLast(BATCH).reversed()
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
            delay(RETRY_AFTER_MS)
            if (tiling.fetching === fetching) tiling.fetching = null
            fetch(tiling)
        }
    }

    // ------------------------------------------------------------ drawing

    private val paint = Paint()
    private val src = Rect()
    private val dst = RectF()

    /** The base stretched over the picture at `placement`, and the tiles over it. */
    fun draw(canvas: Canvas, placement: Placement, view: Size) {
        val (w, h) = pane.size.width * placement.scale to pane.size.height * placement.scale
        dst.set(placement.left, placement.top, placement.left + w, placement.top + h)
        // Magnified pixels stay sharp, reduced ones smoothed.
        paint.isFilterBitmap = w < pane.base.width
        canvas.drawBitmap(pane.base, null, dst, paint)
        val tiling = drawing as? TiledDrawing.Tiling ?: return
        for ((key, tile) in tiling.under) drawTile(canvas, key, tile, placement, view)
        for ((key, tile) in tiling.tiles) drawTile(canvas, key, tile, placement, view)
    }

    private fun drawTile(canvas: Canvas, key: TileKey, tile: Tile, placement: Placement, view: Size) {
        val level = pane.levels[key.level]
        val core = pane.core
        // Screen pixels per level pixel.
        val sx = placement.scale * pane.size.width / level.width.toFloat()
        val sy = placement.scale * pane.size.height / level.height.toFloat()
        val coreW = minOf(core, level.width.toInt() - key.tx * core)
        val coreH = minOf(core, level.height.toInt() - key.ty * core)
        // Edges worked out as the neighbors' are, so tiles meet without a seam.
        dst.set(
            placement.left + key.tx * core * sx,
            placement.top + key.ty * core * sy,
            placement.left + (key.tx * core + coreW) * sx,
            placement.top + (key.ty * core + coreH) * sy,
        )
        if (dst.right < 0f || dst.bottom < 0f || dst.left > view.width || dst.top > view.height) return
        if (tile.coarser) {
            // A quarter of the coarser tile, each pixel covering 2×2 of this one's.
            val x = 1 + (key.tx % 2) * core / 2
            val y = 1 + (key.ty % 2) * core / 2
            src.set(x, y, x + (coreW + 1) / 2, y + (coreH + 1) / 2)
        } else {
            // Inside the gutter, which repeats the neighbors' pixels for filtering.
            src.set(1, 1, 1 + coreW, 1 + coreH)
        }
        paint.isFilterBitmap = (if (tile.coarser) 2 * sx else sx) < 0.999f
        canvas.drawBitmap(tile.bitmap, src, dst, paint)
    }

    companion object {
        private const val BATCH = 4
        private const val RETRY_AFTER_MS = 500L
        /** Tiles of older levels kept under, at most. */
        private const val MAX_UNDER = 96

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
