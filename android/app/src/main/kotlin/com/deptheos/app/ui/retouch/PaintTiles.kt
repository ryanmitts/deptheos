package com.deptheos.app.ui.retouch

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import androidx.annotation.MainThread
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.geometry.Size
import androidx.core.graphics.createBitmap
import com.deptheos.app.engine.AppLog
import com.deptheos.app.engine.Blocking
import com.deptheos.app.engine.ask
import com.deptheos.app.engine.colorSpace
import com.deptheos.app.model.PaintCanvasSink
import com.deptheos.app.model.PaintModel
import com.deptheos.app.ui.viewer.Placement
import com.deptheos.app.ui.viewer.Tile
import com.deptheos.app.ui.viewer.TileKey
import java.nio.ByteBuffer
import java.util.Locale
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
import uniffi.deptheos_ffi.DisplayImage
import uniffi.deptheos_ffi.EngineException
import uniffi.deptheos_ffi.PaintLevel
import uniffi.deptheos_ffi.PaintTile
import uniffi.deptheos_ffi.Request
import uniffi.deptheos_ffi.TileAsk
import uniffi.deptheos_ffi.TileFetched
import uniffi.deptheos_ffi.paintTileCore

private val stateLog = AppLog("state")
private val log = AppLog("paint")

/**
 * The open render's tiles for one canvas, as iOS's `PaintTiles` under its
 * `TiledPictureView`: the level for the zoom, fetched from the paint
 * session for the part in view plus a tile's width, nearest the middle
 * first, a few at a time; tiles a stroke changed are fetched again ahead
 * of the rest. Each lands only while its level is drawn and it is still
 * wanted. A missing tile stands in with a quarter of the coarser one; at
 * full size the session keeps only the tiles this canvas says it wants
 * and sends the rest through `tilesChanged` once rendered.
 *
 * The fewest copies: the bridge copies a tile out once (on a `Blocking`
 * lane), and it goes into a bitmap with `copyPixelsFromBuffer` on the
 * main thread, between frames. A tile fetched again is copied into the
 * bitmap it already has; bitmaps of tiles dropped are reused.
 *
 * Lifecycle: waiting (no level until placed), tiling(k) with its tiles
 * and the batch in flight, gone. Changed only by `update` and `leave`, on
 * the main thread.
 *
 *     waiting ──placed──▶ tiling(k)
 *     tiling(k) ──zoomed to another level──▶ tiling(j), k's tiles under until j's in view land
 *     any ──the canvas left──▶ gone
 */
@MainThread
class PaintTiles(
    private val paint: PaintModel,
    private val levels: List<PaintLevel>,
    scope: CoroutineScope,
) : PaintCanvasSink {
    private sealed interface Drawing {
        data object Waiting : Drawing
        class Tiling(val level: Int) : Drawing {
            /** In view plus a tile's width around: the range last worked out. */
            var cols = IntRange.EMPTY
            var rows = IntRange.EMPTY
            val wanted = HashSet<TileKey>()
            val tiles = HashMap<TileKey, Tile>()
            /** Levels before, drawn under until every tile wanted has landed. */
            val under = HashMap<TileKey, Tile>()
            /** Newest last: fetched first, after `changed`. */
            val queued = ArrayList<TileKey>()
            /** Changed by a stroke, an undo or a render of a full-size tile: fetched ahead of the rest. */
            val changed = LinkedHashSet<TileKey>()
            var fetching: Fetching? = null
        }
        data object Gone : Drawing

        val logName: String
            get() = when (this) {
                Waiting -> "waiting"
                is Tiling -> "tiling level $level"
                Gone -> "gone"
            }
    }

    private val jobs = SupervisorJob(scope.coroutineContext[Job])
    private val scope = CoroutineScope(scope.coroutineContext + jobs)
    private val core = paintTileCore().toInt()

    /** Full size, in pixels. */
    val width = levels[0].width.toFloat()
    val height = levels[0].height.toFloat()

    /** Read in drawing, so a tile landing redraws. */
    val version = mutableIntStateOf(0)

    private var drawing: Drawing = Drawing.Waiting

    /** Bitmaps let go of, by size and space, to reuse. */
    private val pool = HashMap<BitmapKind, ArrayDeque<Bitmap>>()
    private var pooled = 0

    override var fullTilesWanted = 0
        private set

    private class Fetching(val keys: List<TileKey>) {
        var job: Job? = null
    }

    private data class BitmapKind(val width: Int, val height: Int, val space: ColorSpace)

    private fun setDrawing(to: Drawing) {
        if (to !== drawing) stateLog.debug { "paint tiles: ${drawing.logName} → ${to.logName}" }
        (drawing as? Drawing.Tiling)?.takeIf { it !== to }?.fetching?.job?.cancel()
        drawing = to
        redraw()
    }

    private fun redraw() {
        version.intValue++
    }

    /** The canvas left: nothing more is fetched, and no full-size tile is wanted. */
    fun leave() {
        jobs.cancel()
        setDrawing(Drawing.Gone)
        fullTilesWanted = 0
    }

    /** The bitmaps kept to reuse and the older levels drawn under go; what is in view stays. */
    override fun shed() {
        val under = (drawing as? Drawing.Tiling)?.under
        if (pooled == 0 && under.isNullOrEmpty()) return
        log.debug { "shed: $pooled pooled, ${under?.size ?: 0} under" }
        pool.clear()
        pooled = 0
        under?.clear()
        redraw()
    }

    /** The canvas at `placement` in a view of `view`. */
    fun update(placement: Placement, view: Size) {
        val current = drawing
        if (current == Drawing.Gone || view.width <= 0f || placement.scale <= 0f) return
        val k = levelFor(placement.scale)
        val tiling = if (current is Drawing.Tiling && current.level == k) {
            current
        } else {
            Drawing.Tiling(k).also { next ->
                if (current is Drawing.Tiling) keepUnder(current, next)
                setDrawing(next)
            }
        }
        if (updateWanted(tiling, placement, view)) redraw()
        // Said before asking (`PaintSession.keepFullTiles`).
        val full = if (k == 0) tiling.wanted.size else 0
        if (full != fullTilesWanted) {
            fullTilesWanted = full
            paint.fullTilesWantedChanged()
        }
        fetch(tiling)
    }

    /** The coarsest level still reduced on screen, so a screen pixel averages at most 2×2. */
    private fun levelFor(scale: Float): Int {
        if (scale >= 1f) return 0
        return floor(log2(1f / scale)).toInt().coerceIn(0, levels.size - 1)
    }

    /** What `from` drew stays under `to` until its tiles land, while few. */
    private fun keepUnder(from: Drawing.Tiling, to: Drawing.Tiling) {
        val all = from.under + from.tiles
        val kept = if (from.under.size + from.tiles.size <= MAX_UNDER) all else from.tiles
        for ((key, tile) in all) if (kept[key] !== tile) letGo(tile)
        for ((key, tile) in kept) {
            if (key.level == to.level && !tile.coarser) to.tiles[key] = tile else to.under[key] = tile
        }
    }

    /** Wants the tiles in view plus a tile's width and drops the rest; `true` when that changed. */
    private fun updateWanted(tiling: Drawing.Tiling, placement: Placement, view: Size): Boolean {
        val k = tiling.level
        val tiled = levels[k]
        val (lw, lh) = tiled.width.toFloat() to tiled.height.toFloat()
        // Level pixels per screen pixel.
        val px = lw / width / placement.scale
        val py = lh / height / placement.scale
        val side = core.toFloat()
        val x0 = (-placement.left * px - side).coerceIn(0f, lw)
        val x1 = ((view.width - placement.left) * px + side).coerceIn(0f, lw)
        val y0 = (-placement.top * py - side).coerceIn(0f, lh)
        val y1 = ((view.height - placement.top) * py + side).coerceIn(0f, lh)
        val range = { lo: Float, hi: Float, count: Int ->
            if (hi <= lo) IntRange.EMPTY else floor(lo / side).toInt()..(ceil(hi / side).toInt() - 1).coerceIn(0, count - 1)
        }
        val cols = range(x0, x1, tiled.cols.toInt())
        val rows = range(y0, y1, tiled.rows.toInt())
        if (cols == tiling.cols && rows == tiling.rows) return false
        tiling.cols = cols
        tiling.rows = rows
        val (wanted, tiles, queued) = Triple(tiling.wanted, tiling.tiles, tiling.queued)
        wanted.clear()
        for (ty in rows) for (tx in cols) wanted.add(TileKey(k, tx, ty))
        val dropped = tiles.keys.filter { it !in wanted }
        for (key in dropped) tiles.remove(key)?.let(::letGo)
        queued.retainAll(wanted)
        tiling.changed.retainAll(wanted)
        // A batch none of which is wanted any more is let go of.
        tiling.fetching?.takeIf { f -> f.keys.none { it in wanted } }?.let {
            it.job?.cancel()
            tiling.fetching = null
        }
        val inFlight = tiling.fetching?.keys.orEmpty()
        val midX = (view.width / 2 - placement.left) * px / side
        val midY = (view.height / 2 - placement.top) * py / side
        val distance = { key: TileKey -> hypot(key.tx + 0.5f - midX, key.ty + 0.5f - midY) }
        queued.addAll(wanted.filter { it !in tiles && it !in inFlight && it !in queued })
        queued.sortByDescending(distance)
        dropUnderIfCovered(tiling)
        return true
    }

    private fun dropUnderIfCovered(tiling: Drawing.Tiling) {
        if (tiling.under.isNotEmpty() && tiling.wanted.all { tiling.tiles[it]?.coarser == false }) {
            for (tile in tiling.under.values) letGo(tile)
            tiling.under.clear()
        }
    }

    /**
     * Tiles the session changed: those of the level drawn that are
     * wanted are fetched again, and those standing in with a quarter of a
     * coarser tile that changed.
     */
    override fun tilesChanged(tiles: List<PaintTile>) {
        val tiling = drawing as? Drawing.Tiling ?: return
        val k = tiling.level
        var any = false
        for (tile in tiles) {
            val (l, tx, ty) = Triple(tile.level.toInt(), tile.tx.toInt(), tile.ty.toInt())
            tiling.under.remove(TileKey(l, tx, ty))?.let(::letGo)
            when (l) {
                k -> {
                    val key = TileKey(k, tx, ty)
                    if (key in tiling.wanted) any = tiling.changed.add(key) or any
                }
                k + 1 -> for (dy in 0..1) for (dx in 0..1) {
                    val key = TileKey(k, 2 * tx + dx, 2 * ty + dy)
                    if (key in tiling.wanted && tiling.tiles[key]?.coarser != false) any = tiling.changed.add(key) or any
                }
            }
        }
        if (any) fetch(tiling)
    }

    /** The next batch, unless one is in flight: changed tiles first, then the nearest missing. */
    private fun fetch(tiling: Drawing.Tiling) {
        if (drawing !== tiling || tiling.fetching != null) return
        val queued = tiling.queued
        val keys = ArrayList<TileKey>(BATCH)
        val each = tiling.changed.iterator()
        while (keys.size < BATCH && each.hasNext()) {
            keys += each.next()
            each.remove()
        }
        queued.removeAll(keys.toSet())
        while (keys.size < BATCH && queued.isNotEmpty()) keys += queued.removeAt(queued.size - 1)
        if (keys.isEmpty()) return
        // A missing tile stands in with the coarser one; a shown one keeps what it shows.
        val asked = keys.map { TileAsk(it.level.toUInt(), it.tx.toUInt(), it.ty.toUInt(), it !in tiling.tiles) }
        val session = paint.tileSession ?: return
        val batch = Fetching(keys)
        tiling.fetching = batch
        batch.job = scope.launch {
            val began = SystemClock.elapsedRealtimeNanos()
            val landed = try {
                // Copied out of the engine on a lane, not on the main thread.
                Blocking.await { Request().ask { session.tiles(it, asked) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: EngineException.Canceled) {
                return@launch
            } catch (e: Exception) {
                log.warning { "paint tiles didn't come: ${e.message}" }
                failed(tiling, batch)
                return@launch
            }
            val fetched = SystemClock.elapsedRealtimeNanos()
            val applied = landed(tiling, batch, landed)
            measure(applied, fetched - began, SystemClock.elapsedRealtimeNanos() - fetched)
        }
    }

    /** Each placed while its level is drawn and it is wanted; then the next batch. How many were copied. */
    private fun landed(tiling: Drawing.Tiling, batch: Fetching, landed: List<TileFetched>): Int {
        if (drawing !== tiling || tiling.fetching !== batch) return 0
        tiling.fetching = null
        var copied = 0
        for ((key, got) in batch.keys.zip(landed)) {
            if (key !in tiling.wanted) continue
            when (got) {
                is TileFetched.Tile -> if (put(tiling, key, got.image, coarser = false)) copied++
                // Only where nothing finer shows.
                is TileFetched.Coarser ->
                    if (tiling.tiles[key]?.coarser != false && put(tiling, key, got.image, coarser = true)) copied++
                // A full-size tile the session is rendering: it comes through `tilesChanged`.
                TileFetched.Nothing -> Unit
            }
        }
        dropUnderIfCovered(tiling)
        redraw()
        fetch(tiling)
        return copied
    }

    /** `image` into the bitmap `key` has if it fits, else one reused or made. */
    private fun put(tiling: Drawing.Tiling, key: TileKey, image: DisplayImage, coarser: Boolean): Boolean {
        val (w, h) = image.width.toInt() to image.height.toInt()
        if (w == 0 || h == 0 || image.pixels.size != w * h * 4) return false
        val kind = BitmapKind(w, h, image.space.colorSpace)
        val had = tiling.tiles[key]
        val bitmap = had?.bitmap?.takeIf { kindOf(it) == kind } ?: take(kind)
        // The engine's bytes are in the bitmap's own order: one copy.
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(image.pixels))
        if (had != null && had.bitmap !== bitmap) letGo(had)
        tiling.tiles[key] = Tile(bitmap, coarser)
        return true
    }

    private fun kindOf(bitmap: Bitmap) =
        BitmapKind(bitmap.width, bitmap.height, bitmap.colorSpace ?: ColorSpace.get(ColorSpace.Named.SRGB))

    private fun take(kind: BitmapKind): Bitmap {
        pool[kind]?.removeLastOrNull()?.let {
            pooled--
            return it
        }
        return createBitmap(kind.width, kind.height, Bitmap.Config.ARGB_8888, false, kind.space)
    }

    /** A tile no longer drawn: its bitmap kept to reuse, a few. */
    private fun letGo(tile: Tile) {
        if (pooled >= MAX_POOLED || drawing == Drawing.Gone) return
        pool.getOrPut(kindOf(tile.bitmap)) { ArrayDeque() }.addLast(tile.bitmap)
        pooled++
    }

    /** Those still wanted behind the rest, after a pause, so a lasting failure doesn't loop. */
    private fun failed(tiling: Drawing.Tiling, batch: Fetching) {
        if (drawing !== tiling || tiling.fetching !== batch) return
        tiling.queued.addAll(0, batch.keys.filter { it in tiling.wanted && it !in tiling.queued })
        scope.launch {
            delay(RETRY_AFTER_MS)
            if (tiling.fetching === batch) tiling.fetching = null
            fetch(tiling)
        }
    }

    // ------------------------------------------------------------ the cost of a tile, in the log

    private var fetches = 0
    private var copiedTiles = 0
    private var bridgeNanos = 0L
    private var copyNanos = 0L

    /** Each `MEASURED` fetches, at debug: the bridge's time (the call through JNA and the copy out) and the copy into bitmaps. */
    private fun measure(copied: Int, bridge: Long, copy: Long) {
        fetches++
        copiedTiles += copied
        bridgeNanos += bridge
        copyNanos += copy
        if (fetches < MEASURED) return
        val perTile = { nanos: Long -> if (copiedTiles == 0) 0.0 else nanos / 1e6 / copiedTiles }
        val (bridgeMs, copyMs) = perTile(bridgeNanos) to perTile(copyNanos)
        log.debug {
            String.format(
                Locale.ROOT,
                "paint tiles: %d in %d fetches, a tile %.2f ms through the bridge, %.2f ms into its bitmap",
                copiedTiles, fetches, bridgeMs, copyMs,
            )
        }
        fetches = 0
        copiedTiles = 0
        bridgeNanos = 0L
        copyNanos = 0L
    }

    // ------------------------------------------------------------ drawing

    private val brush = Paint()
    private val src = Rect()
    private val dst = RectF()

    /** `floor` (the photo's picture) stretched over the render at `placement`, the tiles over it. */
    fun draw(canvas: Canvas, placement: Placement, view: Size, floor: Bitmap?) {
        if (floor != null) {
            dst.set(placement.left, placement.top, placement.left + width * placement.scale, placement.top + height * placement.scale)
            brush.isFilterBitmap = true
            canvas.drawBitmap(floor, null, dst, brush)
        }
        val tiling = drawing as? Drawing.Tiling ?: return
        for ((key, tile) in tiling.under) drawTile(canvas, key, tile, placement, view)
        for ((key, tile) in tiling.tiles) drawTile(canvas, key, tile, placement, view)
    }

    private fun drawTile(canvas: Canvas, key: TileKey, tile: Tile, placement: Placement, view: Size) {
        val tiled = levels.getOrNull(key.level) ?: return
        // Screen pixels per level pixel.
        val sx = placement.scale * width / tiled.width.toFloat()
        val sy = placement.scale * height / tiled.height.toFloat()
        val coreW = minOf(core, tiled.width.toInt() - key.tx * core)
        val coreH = minOf(core, tiled.height.toInt() - key.ty * core)
        if (coreW <= 0 || coreH <= 0) return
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
        brush.isFilterBitmap = (if (tile.coarser) 2 * sx else sx) < 0.999f
        canvas.drawBitmap(tile.bitmap, src, dst, brush)
    }

    private companion object {
        const val BATCH = 4
        const val RETRY_AFTER_MS = 500L
        /** Tiles of older levels kept under, at most. */
        const val MAX_UNDER = 96
        /** Bitmaps kept to reuse, at most: a screenful at the coarser levels. */
        const val MAX_POOLED = 24
        /** Fetches between lines in the log. */
        const val MEASURED = 60
    }
}
