package com.deptheos.app.ui.tiles

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import androidx.compose.ui.geometry.Size
import com.deptheos.app.ui.viewer.Placement
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.log2

// What the viewer's tiles (`PictureTiles`) and Retouch's (`PaintTiles`)
// share: each keeps its own lifecycle and bitmaps.

/** A tile of one level of a picture. */
data class TileKey(val level: Int, val tx: Int, val ty: Int)

/** A tile as it landed: its own, or a quarter of the one a level coarser until it is in. */
class Tile(val bitmap: Bitmap, val coarser: Boolean)

/** Tiles asked for at once. */
const val TILE_BATCH = 4

/** The pause before a failed batch is asked again. */
const val TILE_RETRY_AFTER_MS = 500L

/** Tiles of older levels kept under, at most. */
const val MAX_UNDER = 96

/** The coarsest of `levels` still reduced on screen, so a screen pixel averages at most 2×2. */
fun levelFor(perFinest: Float, levels: Int): Int {
    if (perFinest >= 1f) return 0
    return floor(log2(1f / perFinest)).toInt().coerceIn(0, levels - 1)
}

/**
 * What a level drew that stays under the next: all of it while few, else
 * its own tiles. Each kept tile goes to `tiles` when of `level` and not a
 * stand-in, else to `under`; the rest go to `dropped`.
 */
fun carryUnder(
    from: Map<TileKey, Tile>,
    fromUnder: Map<TileKey, Tile>,
    level: Int,
    tiles: MutableMap<TileKey, Tile>,
    under: MutableMap<TileKey, Tile>,
    dropped: (Tile) -> Unit = {},
) {
    val keepAll = fromUnder.size + from.size <= MAX_UNDER
    if (!keepAll) fromUnder.values.forEach(dropped)
    val kept = if (keepAll) fromUnder + from else from
    for ((key, tile) in kept) {
        if (key.level == level && !tile.coarser) tiles[key] = tile else under[key] = tile
    }
}

/** A level's tiles in view plus a tile's width around, and the view's middle in tiles. */
class TileWindow private constructor(
    val cols: IntRange,
    val rows: IntRange,
    private val midX: Float,
    private val midY: Float,
) {
    /** Every tile of `level` in the window. */
    fun keys(level: Int): Set<TileKey> = buildSet { for (ty in rows) for (tx in cols) add(TileKey(level, tx, ty)) }

    /** Adds `missing` to `queued` and orders it so the tiles nearest the middle are last, fetched first. */
    fun queueMiddleOut(queued: MutableList<TileKey>, missing: Collection<TileKey>) {
        queued.addAll(missing)
        queued.sortByDescending { hypot(it.tx + 0.5f - midX, it.ty + 0.5f - midY) }
    }

    companion object {
        /**
         * For a level of `levelWidth` × `levelHeight` in tiles of `core`,
         * `cols` × `rows` of them, of a picture `picture` wide and high in
         * `placement`'s units, in a view of `view`.
         */
        fun of(
            levelWidth: Float,
            levelHeight: Float,
            cols: Int,
            rows: Int,
            core: Int,
            picture: Size,
            placement: Placement,
            view: Size,
        ): TileWindow {
            // Level pixels per screen pixel.
            val px = levelWidth / picture.width / placement.scale
            val py = levelHeight / picture.height / placement.scale
            val side = core.toFloat()
            val x0 = (-placement.left * px - side).coerceIn(0f, levelWidth)
            val x1 = ((view.width - placement.left) * px + side).coerceIn(0f, levelWidth)
            val y0 = (-placement.top * py - side).coerceIn(0f, levelHeight)
            val y1 = ((view.height - placement.top) * py + side).coerceIn(0f, levelHeight)
            val range = { lo: Float, hi: Float, count: Int ->
                if (hi <= lo) IntRange.EMPTY else floor(lo / side).toInt()..(ceil(hi / side).toInt() - 1).coerceIn(0, count - 1)
            }
            return TileWindow(
                range(x0, x1, cols),
                range(y0, y1, rows),
                (view.width / 2 - placement.left) * px / side,
                (view.height / 2 - placement.top) * py / side,
            )
        }
    }
}

/** Draws a picture's tiles, with the one `Paint` and rects it reuses. Main thread only. */
class TileDrawer {
    private val paint = Paint()
    private val src = Rect()
    private val dst = RectF()

    /** `bitmap` stretched over the picture, `picture` wide and high, at `placement`. */
    fun drawWhole(canvas: Canvas, bitmap: Bitmap, picture: Size, placement: Placement, filter: Boolean) {
        dst.set(placement.left, placement.top, placement.left + picture.width * placement.scale, placement.top + picture.height * placement.scale)
        paint.isFilterBitmap = filter
        canvas.drawBitmap(bitmap, null, dst, paint)
    }

    /** `tile` where `key` falls, of a level `levelWidth` × `levelHeight` in tiles of `core`; skipped out of view. */
    fun drawTile(
        canvas: Canvas,
        key: TileKey,
        tile: Tile,
        levelWidth: Int,
        levelHeight: Int,
        core: Int,
        picture: Size,
        placement: Placement,
        view: Size,
    ) {
        // Screen pixels per level pixel.
        val sx = placement.scale * picture.width / levelWidth.toFloat()
        val sy = placement.scale * picture.height / levelHeight.toFloat()
        val coreW = minOf(core, levelWidth - key.tx * core)
        val coreH = minOf(core, levelHeight - key.ty * core)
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
        paint.isFilterBitmap = (if (tile.coarser) 2 * sx else sx) < 0.999f
        canvas.drawBitmap(tile.bitmap, src, dst, paint)
    }
}
